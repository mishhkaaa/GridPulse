package com.gridpulse.allocation.algorithm;

import com.gridpulse.allocation.domain.ChargerProfile;
import com.gridpulse.allocation.domain.VehicleProfile;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/**
 * Pure allocation algorithm — version "deadline-weighted-1".
 * No I/O: takes inputs, returns a proposal. Exhaustively unit-testable.
 * Doc: docs/services/allocation-service.md §5
 *
 * Priority class base scores: STANDARD=30, PRIORITY=60, EMERGENCY=90.
 * Urgency bonus: +10 × clamp(requiredKw / requestedKw, 0, 1).
 * Charger selection: compatible connector, status=AVAILABLE, best-fit (smallest maxPower >= requestedKw).
 */
public class AllocationAlgorithm {

    public static final String VERSION = "deadline-weighted-1";

    private static final BigDecimal MARGIN_FACTOR = new BigDecimal("1.2");

    // Priority class base scores
    private static final int EMERGENCY_BASE = 90;
    private static final int PRIORITY_BASE = 60;
    private static final int STANDARD_BASE = 30;

    private final BigDecimal minChargePowerKw;

    public AllocationAlgorithm(BigDecimal minChargePowerKw) {
        this.minChargePowerKw = minChargePowerKw;
    }

    /**
     * Compute an allocation proposal.
     *
     * @param vehicle      vehicle read model
     * @param initialSoc   current SoC (0-100)
     * @param targetSoc    desired SoC (0-100)
     * @param departureAt  when the vehicle must leave
     * @param now          current clock (injected for testability)
     * @param candidates   compatible chargers in read-model status AVAILABLE
     * @param preferredStation if non-null, restrict to that station
     * @return proposal (feasible) or rejection
     */
    public AllocationProposal compute(VehicleProfile vehicle,
                                       BigDecimal initialSoc,
                                       BigDecimal targetSoc,
                                       Instant departureAt,
                                       Instant now,
                                       List<ChargerProfile> candidates,
                                       UUID preferredStation) {
        // Step 1: energy needed
        var socDelta = targetSoc.subtract(initialSoc).divide(new BigDecimal("100"), 10, RoundingMode.HALF_UP);
        var energyKwh = socDelta.multiply(vehicle.getBatteryCapacityKwh()).setScale(3, RoundingMode.HALF_UP);

        // Step 2: time remaining and minimum power
        var hoursLeft = ChronoUnit.MILLIS.between(now, departureAt) / 3_600_000.0;
        if (hoursLeft <= 0) {
            return AllocationProposal.reject("DEADLINE_PASSED", false);
        }
        var requiredKw = energyKwh.divide(BigDecimal.valueOf(hoursLeft), 3, RoundingMode.CEILING);

        // Step 3: filter candidates
        var filtered = candidates.stream()
                .filter(c -> c.isAvailable())
                .filter(c -> compatibleConnector(vehicle.getConnectorType(), c.getConnectorType()))
                .filter(c -> preferredStation == null || c.getStationId().equals(preferredStation))
                .toList();

        if (filtered.isEmpty()) {
            return AllocationProposal.reject("NO_CHARGER_AVAILABLE", true);
        }

        // Best charger: smallest maxPower >= requestedKw, then largest headroom
        var vehicleMaxKw = vehicle.getMaxChargePowerKw();

        // Feasibility check: can ANY charger deliver requiredKw?
        var bestMaxKw = filtered.stream()
                .map(ChargerProfile::getMaxPowerKw)
                .max(Comparator.naturalOrder())
                .orElse(BigDecimal.ZERO);
        var deliverableMax = vehicleMaxKw.min(bestMaxKw);
        if (requiredKw.compareTo(deliverableMax) > 0) {
            return AllocationProposal.reject("DEADLINE_INFEASIBLE", false);
        }

        // Step 4: requestedKw with 20% margin, minKw floor
        var requestedKw = vehicleMaxKw.min(bestMaxKw)
                .min(requiredKw.multiply(MARGIN_FACTOR).max(minChargePowerKw))
                .setScale(3, RoundingMode.FLOOR);
        var minKw = minChargePowerKw.max(requiredKw.min(requestedKw)).setScale(3, RoundingMode.CEILING);

        // Step 5: select best charger (best-fit: smallest maxPower >= requestedKw)
        // Must capture a final/effectively-final reference for the lambda
        final var requestedKwForFilter = requestedKw;
        var bestCharger = filtered.stream()
                .filter(c -> c.getMaxPowerKw().compareTo(requestedKwForFilter) >= 0)
                .min(Comparator.comparing(ChargerProfile::getMaxPowerKw))
                .orElseGet(() ->
                        // If no charger >= requestedKw, take the most powerful
                        filtered.stream()
                                .max(Comparator.comparing(ChargerProfile::getMaxPowerKw))
                                .orElseThrow());

        // Recalculate with actual charger limits
        requestedKw = vehicleMaxKw.min(bestCharger.getMaxPowerKw())
                .min(requestedKw)
                .setScale(3, RoundingMode.FLOOR);

        // Step 6: priority
        int priority = priorityScore(vehicle.getPriorityClass(), requiredKw, requestedKw);

        return AllocationProposal.success(
                bestCharger.getChargerId(),
                bestCharger.getFeederId(),
                requestedKw,
                minKw,
                energyKwh,
                priority);
    }

    /**
     * Queue score for ordering waiting requests (higher = evaluated first).
     * Weights injected so this is testable with any configuration.
     */
    public double queueScore(String priorityClass, BigDecimal requiredKw, BigDecimal requestedKw,
                              long waitMinutes, double urgencyWeight, double priorityClassWeight,
                              double waitTimeWeight) {
        var classScore = switch (priorityClass) {
            case "EMERGENCY" -> 1.0;
            case "PRIORITY" -> 0.667;
            default -> 0.333;
        };
        var urgency = requestedKw.compareTo(BigDecimal.ZERO) > 0
                ? Math.min(1.0, requiredKw.doubleValue() / requestedKw.doubleValue())
                : 0.0;
        return urgencyWeight * urgency
                + priorityClassWeight * classScore
                + waitTimeWeight * Math.min(waitMinutes / 60.0, 1.0);
    }

    private int priorityScore(String priorityClass, BigDecimal requiredKw, BigDecimal requestedKw) {
        int base = switch (priorityClass) {
            case "EMERGENCY" -> EMERGENCY_BASE;
            case "PRIORITY" -> PRIORITY_BASE;
            default -> STANDARD_BASE;
        };
        double urgency = requestedKw.compareTo(BigDecimal.ZERO) > 0
                ? Math.min(1.0, requiredKw.doubleValue() / requestedKw.doubleValue())
                : 0.0;
        return base + (int) Math.round(10 * urgency);
    }

    private boolean compatibleConnector(String vehicleConnector, String chargerConnector) {
        // TYPE2 charger supports TYPE2 vehicles; CCS2 supports CCS2; CHADEMO supports CHADEMO
        // In a real system this would have an adapter matrix; MVP: exact match
        return vehicleConnector.equals(chargerConnector);
    }
}
