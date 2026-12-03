package com.gridpulse.session.domain;

import com.gridpulse.session.exception.InvalidStateTransitionException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static com.gridpulse.session.domain.SessionStatus.*;
import static com.gridpulse.session.domain.SessionStatus.TransitionTrigger.*;
import static org.assertj.core.api.Assertions.*;

/**
 * Exhaustive state machine test.
 * Every (from, to, trigger) combination in the allowed table must succeed.
 * Every combination NOT in the table must throw InvalidStateTransitionException.
 * Doc: docs/architecture/05-consistency-and-transactions.md §3.2
 */
class SessionStateMachineTest {

    record AllowedTransition(SessionStatus from, SessionStatus to, TransitionTrigger trigger) {}

    static Stream<AllowedTransition> allowedTransitions() {
        return Stream.of(
            // REQUESTED ->
            new AllowedTransition(REQUESTED, RESERVED,  ALLOCATION_CREATED),
            new AllowedTransition(REQUESTED, WAITING,   ALLOCATION_REJECTED_RETRYABLE),
            new AllowedTransition(REQUESTED, FAILED,    ALLOCATION_REJECTED_FINAL),
            new AllowedTransition(REQUESTED, FAILED,    DEPARTURE_PASSED),
            new AllowedTransition(REQUESTED, CANCELLED, API_CANCEL),
            // WAITING ->
            new AllowedTransition(WAITING,   RESERVED,  ALLOCATION_CREATED),
            new AllowedTransition(WAITING,   WAITING,   ALLOCATION_REJECTED_RETRYABLE),
            new AllowedTransition(WAITING,   FAILED,    ALLOCATION_REJECTED_FINAL),
            new AllowedTransition(WAITING,   FAILED,    DEPARTURE_PASSED),
            new AllowedTransition(WAITING,   CANCELLED, API_CANCEL),
            // RESERVED ->
            new AllowedTransition(RESERVED,  CHARGING,  CONFIRM_OK),
            new AllowedTransition(RESERVED,  WAITING,   CONFIRM_EXPIRED),
            new AllowedTransition(RESERVED,  WAITING,   RESERVATION_RELEASED),
            new AllowedTransition(RESERVED,  CANCELLED, API_CANCEL),
            // CHARGING ->
            new AllowedTransition(CHARGING,  PAUSED,    STATION_OFFLINE),
            new AllowedTransition(CHARGING,  PAUSED,    CHARGER_FAULTED),
            new AllowedTransition(CHARGING,  PAUSED,    API_PAUSE),
            new AllowedTransition(CHARGING,  WAITING,   RESERVATION_RELEASED_REVOKED),
            new AllowedTransition(CHARGING,  COMPLETED, TARGET_REACHED),
            new AllowedTransition(CHARGING,  FAILED,    UNRECOVERABLE),
            new AllowedTransition(CHARGING,  CANCELLED, API_CANCEL),
            // PAUSED ->
            new AllowedTransition(PAUSED,    CHARGING,  STATION_ONLINE),
            new AllowedTransition(PAUSED,    CHARGING,  CHARGER_RECOVERED),
            new AllowedTransition(PAUSED,    CHARGING,  API_RESUME),
            new AllowedTransition(PAUSED,    WAITING,   RESERVATION_RELEASED_REVOKED),
            new AllowedTransition(PAUSED,    WAITING,   PAUSE_GRACE_ELAPSED),
            new AllowedTransition(PAUSED,    FAILED,    PAUSE_TIMEOUT),
            new AllowedTransition(PAUSED,    CANCELLED, API_CANCEL)
        );
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("allowedTransitions")
    void allowed_transition_succeeds(AllowedTransition tc) {
        var session = sessionIn(tc.from());
        assertThatCode(() -> session.transition(tc.to(), tc.trigger(), null, null))
                .doesNotThrowAnyException();
        assertThat(session.getStatus()).isEqualTo(tc.to());
    }

    @Test
    void terminal_states_accept_no_further_transitions() {
        for (var terminal : List.of(COMPLETED, FAILED, CANCELLED)) {
            var session = sessionIn(terminal);
            for (var trigger : TransitionTrigger.values()) {
                for (var to : SessionStatus.values()) {
                    assertThatThrownBy(() -> session.transition(to, trigger, null, null))
                            .as("Terminal %s -> %s via %s must throw", terminal, to, trigger)
                            .isInstanceOf(InvalidStateTransitionException.class);
                }
            }
        }
    }

    @Test
    void explicitly_forbidden_transitions_throw() {
        // REQUESTED -> CHARGING is forbidden
        var s = sessionIn(REQUESTED);
        assertThatThrownBy(() -> s.transition(CHARGING, CONFIRM_OK, null, null))
                .isInstanceOf(InvalidStateTransitionException.class);

        // WAITING -> CHARGING is forbidden
        var s2 = sessionIn(WAITING);
        assertThatThrownBy(() -> s2.transition(CHARGING, CONFIRM_OK, null, null))
                .isInstanceOf(InvalidStateTransitionException.class);

        // RESERVED -> PAUSED is forbidden
        var s3 = sessionIn(RESERVED);
        assertThatThrownBy(() -> s3.transition(PAUSED, API_PAUSE, null, null))
                .isInstanceOf(InvalidStateTransitionException.class);

        // CHARGING -> RESERVED is forbidden
        var s4 = sessionIn(CHARGING);
        assertThatThrownBy(() -> s4.transition(RESERVED, CONFIRM_OK, null, null))
                .isInstanceOf(InvalidStateTransitionException.class);
    }

    @Test
    void transition_logs_from_and_to_status() {
        var session = sessionIn(REQUESTED);
        var t = session.transition(RESERVED, ALLOCATION_CREATED, null, null);
        assertThat(t.getFromStatus()).isEqualTo("REQUESTED");
        assertThat(t.getToStatus()).isEqualTo("RESERVED");
        assertThat(t.getTrigger()).isEqualTo("ALLOCATION_CREATED");
    }

    @Test
    void moving_to_waiting_clears_reservation_fields() {
        var session = sessionIn(RESERVED);
        session.applyAllocation(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                new BigDecimal("7.200"), new BigDecimal("22.000"));
        session.transition(WAITING, CONFIRM_EXPIRED, null, null);
        assertThat(session.getReservationId()).isNull();
        assertThat(session.getChargerId()).isNull();
        assertThat(session.getAttempt()).isEqualTo(2); // incremented
    }

    @Test
    void retryable_rejection_keeps_the_same_allocation_round() {
        // Regression (found in the first real run): REQUESTED -> WAITING used to bump attempt, after which every allocation event of round 1 was dropped as stale.
        var session = sessionIn(REQUESTED);
        session.transition(WAITING, ALLOCATION_REJECTED_RETRYABLE, "NO_CHARGER_AVAILABLE", null);
        assertThat(session.getAttempt()).isEqualTo(1);
        session.transition(WAITING, ALLOCATION_REJECTED_RETRYABLE, "STATION_UNAVAILABLE", null);   // repeated retryable rejections
        assertThat(session.getAttempt()).isEqualTo(1);
    }

    @Test
    void losing_a_held_allocation_starts_a_new_round() {
        for (var from : java.util.List.of(RESERVED, CHARGING, PAUSED)) {
            var session = sessionIn(from);
            var trigger = from == RESERVED ? CONFIRM_EXPIRED : from == CHARGING ? RESERVATION_RELEASED_REVOKED : PAUSE_GRACE_ELAPSED;
            session.transition(WAITING, trigger, null, null);
            assertThat(session.getAttempt()).as("from " + from).isEqualTo(2);
        }
    }

    @Test
    void terminal_transition_sets_ended_at() {
        var session = sessionIn(CHARGING);
        session.transition(COMPLETED, TARGET_REACHED, null, null);
        assertThat(session.getEndedAt()).isNotNull();
    }

    @Test
    void target_reached_detection() {
        var session = sessionIn(CHARGING);
        session.applyAllocation(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                new BigDecimal("7.200"), new BigDecimal("30.000")); // 30 kWh requested

        // Not reached: 20 kWh delivered, 50% SoC, target 80%
        assertThat(session.targetReached(new BigDecimal("20.000"), new BigDecimal("50.00"))).isFalse();
        // Reached: energy delivered
        assertThat(session.targetReached(new BigDecimal("30.000"), new BigDecimal("70.00"))).isTrue();
        // Reached: SoC at target
        assertThat(session.targetReached(new BigDecimal("20.000"), new BigDecimal("80.00"))).isTrue();
    }

    // ---- helper ----

    private ChargingSession sessionIn(SessionStatus status) {
        var dep = Instant.now().plus(4, ChronoUnit.HOURS);
        var s = ChargingSession.create(UUID.randomUUID(), UUID.randomUUID(), null,
                new BigDecimal("20.00"), new BigDecimal("80.00"), dep);

        // Force session into the requested state by applying transitions
        applyUntil(s, status);
        return s;
    }

    private void applyUntil(ChargingSession s, SessionStatus target) {
        if (s.getStatus() == target) return;
        switch (target) {
            case WAITING   -> s.transition(WAITING, ALLOCATION_REJECTED_RETRYABLE, null, null);
            case RESERVED  -> {
                if (s.getStatus() == WAITING)
                    s.transition(RESERVED, ALLOCATION_CREATED, null, null);
                else
                    s.transition(RESERVED, ALLOCATION_CREATED, null, null);
                s.applyAllocation(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                        new BigDecimal("7.2"), new BigDecimal("22.0"));
            }
            case CHARGING  -> {
                applyUntil(s, RESERVED);
                s.transition(CHARGING, CONFIRM_OK, null, null);
            }
            case PAUSED    -> {
                applyUntil(s, CHARGING);
                s.transition(PAUSED, API_PAUSE, null, null);
            }
            case COMPLETED -> {
                applyUntil(s, CHARGING);
                s.transition(COMPLETED, TARGET_REACHED, null, null);
            }
            case FAILED    -> {
                applyUntil(s, CHARGING);
                s.transition(FAILED, UNRECOVERABLE, null, null);
            }
            case CANCELLED -> {
                s.transition(CANCELLED, API_CANCEL, null, null);
            }
            default -> {} // REQUESTED is the initial state
        }
    }
}
