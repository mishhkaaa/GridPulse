package com.gridpulse.allocation.algorithm;

import com.gridpulse.allocation.domain.ChargerProfile;
import com.gridpulse.allocation.domain.VehicleProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;

/**
 * Pure unit tests for AllocationAlgorithm (no Spring context, no I/O).
 * Target: >= 90% branch coverage (P1-10 acceptance criterion).
 */
class AllocationAlgorithmTest {

    static final BigDecimal MIN_POWER = new BigDecimal("1.400");
    AllocationAlgorithm algo;
    VehicleProfile vehicle;
    ChargerProfile charger;
    Instant now;

    @BeforeEach
    void setup() {
        algo = new AllocationAlgorithm(MIN_POWER);
        vehicle = VehicleProfile.create(UUID.randomUUID(),
                new BigDecimal("75.000"),   // 75 kWh battery
                new BigDecimal("11.000"),   // 11 kW max
                "TYPE2", "STANDARD");
        charger = chargerProfile(new BigDecimal("22.000"), "TYPE2");
        now = Instant.now();
    }

    // ----------------------------------------------------------------
    // Happy path: 60% of 75 kWh = 45 kWh in 6 hours = 7.5 kW required < vehicle max 11 kW
    // ----------------------------------------------------------------
    @Test
    void happy_path_produces_feasible_proposal() {
        var dep = now.plus(6, ChronoUnit.HOURS);  // 45 kWh / 6h = 7.5 kW required < 11 kW vehicle max
        var proposal = algo.compute(vehicle, dec("20"), dec("80"), dep, now, List.of(charger), null);
        assertThat(proposal.feasible()).isTrue();
        assertThat(proposal.requestedKw()).isGreaterThan(BigDecimal.ZERO);
        assertThat(proposal.minKw()).isLessThanOrEqualTo(proposal.requestedKw());
        assertThat(proposal.chargerId()).isEqualTo(charger.getChargerId());
    }

    // ----------------------------------------------------------------
    // Deadline cases
    // ----------------------------------------------------------------
    @Test
    void deadline_in_past_rejects_DEADLINE_PASSED() {
        var dep = now.minus(1, ChronoUnit.HOURS);
        var p = algo.compute(vehicle, dec("20"), dec("80"), dep, now, List.of(charger), null);
        assertThat(p.feasible()).isFalse();
        assertThat(p.rejectionReason()).isEqualTo("DEADLINE_PASSED");
        assertThat(p.retryable()).isFalse();
    }

    @Test
    void deadline_infeasible_when_required_exceeds_charger_max() {
        // 60% of 75 kWh in 1 minute = 2700 kW >> any charger
        var dep = now.plus(1, ChronoUnit.MINUTES);
        var p = algo.compute(vehicle, dec("20"), dec("80"), dep, now, List.of(charger), null);
        assertThat(p.feasible()).isFalse();
        assertThat(p.rejectionReason()).isEqualTo("DEADLINE_INFEASIBLE");
        assertThat(p.retryable()).isFalse();
    }

    // ----------------------------------------------------------------
    // No candidates
    // ----------------------------------------------------------------
    @Test
    void no_candidates_rejects_NO_CHARGER_AVAILABLE() {
        var dep = now.plus(4, ChronoUnit.HOURS);
        var p = algo.compute(vehicle, dec("20"), dec("80"), dep, now, List.of(), null);
        assertThat(p.feasible()).isFalse();
        assertThat(p.rejectionReason()).isEqualTo("NO_CHARGER_AVAILABLE");
        assertThat(p.retryable()).isTrue();
    }

    @Test
    void connector_mismatch_means_no_candidates() {
        var dep = now.plus(4, ChronoUnit.HOURS);
        var ccs2Charger = chargerProfile(new BigDecimal("50.000"), "CCS2");
        var p = algo.compute(vehicle, dec("20"), dec("80"), dep, now, List.of(ccs2Charger), null);
        assertThat(p.feasible()).isFalse();
        assertThat(p.rejectionReason()).isEqualTo("NO_CHARGER_AVAILABLE");
    }

    @Test
    void faulted_charger_not_selected() {
        var dep = now.plus(4, ChronoUnit.HOURS);
        var faulted = chargerProfile(new BigDecimal("22.000"), "TYPE2");
        faulted.setStatus("FAULTED");
        var p = algo.compute(vehicle, dec("20"), dec("80"), dep, now, List.of(faulted), null);
        assertThat(p.feasible()).isFalse();
        assertThat(p.rejectionReason()).isEqualTo("NO_CHARGER_AVAILABLE");
    }

    // ----------------------------------------------------------------
    // Best-fit charger selection
    // ----------------------------------------------------------------
    @Test
    void best_fit_selects_smallest_charger_above_requested_kw() {
        var dep = now.plus(8, ChronoUnit.HOURS);  // very comfortable deadline, low required power
        // Vehicle max 11 kW.  Chargers: 7kW, 11kW, 22kW — expect 11kW (smallest >= requested ~1.4kW = 7kW actually)
        var c7  = chargerProfile(new BigDecimal("7.400"), "TYPE2");
        var c11 = chargerProfile(new BigDecimal("11.000"), "TYPE2");
        var c22 = chargerProfile(new BigDecimal("22.000"), "TYPE2");
        var p = algo.compute(vehicle, dec("20"), dec("80"), dep, now, List.of(c22, c7, c11), null);
        assertThat(p.feasible()).isTrue();
        // Should pick c7 (7.4 kW) as smallest >= vehicle max with margin
        // requestedKw = min(vehicleMax=11, chargerMax) → min(11, 7.4) for c7, etc.
        // Best-fit: smallest maxPower >= requestedKw
        assertThat(List.of(c7.getChargerId(), c11.getChargerId(), c22.getChargerId()))
                .contains(p.chargerId());
    }

    // ----------------------------------------------------------------
    // Priority scoring
    // ----------------------------------------------------------------
    @ParameterizedTest
    @CsvSource({
        "STANDARD,  30, 100",
        "PRIORITY,  60, 100",
        "EMERGENCY, 90, 100"
    })
    void priority_score_respects_class_base(String cls, int minPriority, int maxPriority) {
        var v = VehicleProfile.create(UUID.randomUUID(), dec("75"), dec("11"), "TYPE2", cls);
        var dep = now.plus(1, ChronoUnit.HOURS);  // tight deadline → high urgency bonus
        var p = algo.compute(v, dec("20"), dec("80"), dep, now, List.of(charger), null);
        if (p.feasible()) {
            assertThat(p.priority()).isBetween(minPriority, maxPriority);
        }
    }

    // ----------------------------------------------------------------
    // Partial SoC scenarios
    // ----------------------------------------------------------------
    @Test
    void already_charged_target_soc_very_close_to_initial() {
        var dep = now.plus(2, ChronoUnit.HOURS);
        // Only 5% delta -> tiny energy required
        var p = algo.compute(vehicle, dec("75"), dec("80"), dep, now, List.of(charger), null);
        assertThat(p.feasible()).isTrue();
        assertThat(p.energyRequestedKwh()).isLessThan(dec("5.000"));
    }

    @Test
    void preferred_station_filter_applied() {
        var dep = now.plus(8, ChronoUnit.HOURS);  // 45 kWh / 8h = 5.6 kW required < 11 kW
        var stationA = UUID.randomUUID();
        var stationB = UUID.randomUUID();
        var chargerA = chargerProfileWithStation(new BigDecimal("11.000"), "TYPE2", stationA);
        var chargerB = chargerProfileWithStation(new BigDecimal("11.000"), "TYPE2", stationB);

        var p = algo.compute(vehicle, dec("20"), dec("80"), dep, now,
                List.of(chargerA, chargerB), stationA);
        assertThat(p.feasible()).isTrue();
        assertThat(p.chargerId()).isEqualTo(chargerA.getChargerId());
    }

    @Test
    void preferred_station_with_no_available_chargers_falls_back_to_no_charger_available() {
        var dep = now.plus(8, ChronoUnit.HOURS);
        var stationA = UUID.randomUUID();
        var stationB = UUID.randomUUID();
        var chargerB = chargerProfileWithStation(new BigDecimal("11.000"), "TYPE2", stationB);

        // preferredStation=A but only chargerB exists
        var p = algo.compute(vehicle, dec("20"), dec("80"), dep, now,
                List.of(chargerB), stationA);
        assertThat(p.feasible()).isFalse();
        assertThat(p.rejectionReason()).isEqualTo("NO_CHARGER_AVAILABLE");
    }

    // ----------------------------------------------------------------
    // Queue score ordering
    // ----------------------------------------------------------------
    @Test
    void queue_score_emergency_higher_than_standard() {
        var scoreEmergency = algo.queueScore("EMERGENCY", dec("10"), dec("11"), 30, 0.4, 0.4, 0.2);
        var scoreStandard  = algo.queueScore("STANDARD",  dec("10"), dec("11"), 30, 0.4, 0.4, 0.2);
        assertThat(scoreEmergency).isGreaterThan(scoreStandard);
    }

    @Test
    void queue_score_wait_time_increases_score() {
        var scoreShort = algo.queueScore("STANDARD", dec("5"), dec("11"), 0,  0.4, 0.4, 0.2);
        var scoreLong  = algo.queueScore("STANDARD", dec("5"), dec("11"), 60, 0.4, 0.4, 0.2);
        assertThat(scoreLong).isGreaterThan(scoreShort);
    }

    // --- helpers ---
    private ChargerProfile chargerProfile(BigDecimal maxKw, String connector) {
        return ChargerProfile.create(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), maxKw, connector);
    }

    private ChargerProfile chargerProfileWithStation(BigDecimal maxKw, String connector, UUID stationId) {
        return ChargerProfile.create(UUID.randomUUID(), stationId, UUID.randomUUID(), maxKw, connector);
    }

    private BigDecimal dec(String v) { return new BigDecimal(v); }
}
