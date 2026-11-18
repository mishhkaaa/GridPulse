package com.gridpulse.session.domain;

import java.util.Set;

/**
 * Authoritative session status enum and transition table.
 * Doc: docs/architecture/05-consistency-and-transactions.md §3.2
 *
 * Any transition not listed here is FORBIDDEN.
 * Terminal states (COMPLETED, FAILED, CANCELLED) accept no further transitions.
 */
public enum SessionStatus {
    REQUESTED, WAITING, RESERVED, CHARGING, PAUSED, COMPLETED, FAILED, CANCELLED;

    public static final Set<SessionStatus> TERMINAL = Set.of(COMPLETED, FAILED, CANCELLED);

    public boolean isTerminal() {
        return TERMINAL.contains(this);
    }

    /**
     * Returns true if the transition from this status to {@code to} is allowed
     * for the given trigger type.
     * This is the single enforcement point — the Session service must only use
     * this method to validate transitions (INV-5).
     */
    public boolean canTransitionTo(SessionStatus to, TransitionTrigger trigger) {
        return switch (this) {
            case REQUESTED -> switch (to) {
                case RESERVED  -> trigger == TransitionTrigger.ALLOCATION_CREATED;
                case WAITING   -> trigger == TransitionTrigger.ALLOCATION_REJECTED_RETRYABLE;
                case FAILED    -> trigger == TransitionTrigger.ALLOCATION_REJECTED_FINAL
                                  || trigger == TransitionTrigger.DEPARTURE_PASSED;
                case CANCELLED -> trigger == TransitionTrigger.API_CANCEL;
                default -> false;
            };
            case WAITING -> switch (to) {
                case RESERVED  -> trigger == TransitionTrigger.ALLOCATION_CREATED;
                case WAITING   -> trigger == TransitionTrigger.ALLOCATION_REJECTED_RETRYABLE;
                case FAILED    -> trigger == TransitionTrigger.ALLOCATION_REJECTED_FINAL
                                  || trigger == TransitionTrigger.DEPARTURE_PASSED;
                case CANCELLED -> trigger == TransitionTrigger.API_CANCEL;
                default -> false;
            };
            case RESERVED -> switch (to) {
                case CHARGING  -> trigger == TransitionTrigger.CONFIRM_OK;
                case WAITING   -> trigger == TransitionTrigger.CONFIRM_EXPIRED
                                  || trigger == TransitionTrigger.RESERVATION_RELEASED;
                case CANCELLED -> trigger == TransitionTrigger.API_CANCEL;
                default -> false;
            };
            case CHARGING -> switch (to) {
                case PAUSED    -> trigger == TransitionTrigger.STATION_OFFLINE
                                  || trigger == TransitionTrigger.CHARGER_FAULTED
                                  || trigger == TransitionTrigger.API_PAUSE;
                case WAITING   -> trigger == TransitionTrigger.RESERVATION_RELEASED_REVOKED;
                case COMPLETED -> trigger == TransitionTrigger.TARGET_REACHED;
                case FAILED    -> trigger == TransitionTrigger.UNRECOVERABLE;
                case CANCELLED -> trigger == TransitionTrigger.API_CANCEL;
                default -> false;
            };
            case PAUSED -> switch (to) {
                case CHARGING  -> trigger == TransitionTrigger.STATION_ONLINE
                                  || trigger == TransitionTrigger.CHARGER_RECOVERED
                                  || trigger == TransitionTrigger.API_RESUME;
                case WAITING   -> trigger == TransitionTrigger.RESERVATION_RELEASED_REVOKED
                                  || trigger == TransitionTrigger.PAUSE_GRACE_ELAPSED;
                case FAILED    -> trigger == TransitionTrigger.PAUSE_TIMEOUT;
                case CANCELLED -> trigger == TransitionTrigger.API_CANCEL;
                default -> false;
            };
            case COMPLETED, FAILED, CANCELLED -> false; // terminal: no transitions
        };
    }

    public enum TransitionTrigger {
        ALLOCATION_CREATED,
        ALLOCATION_REJECTED_RETRYABLE,
        ALLOCATION_REJECTED_FINAL,
        CONFIRM_OK,
        CONFIRM_EXPIRED,
        RESERVATION_RELEASED,
        RESERVATION_RELEASED_REVOKED,
        TARGET_REACHED,
        STATION_OFFLINE,
        CHARGER_FAULTED,
        STATION_ONLINE,
        CHARGER_RECOVERED,
        PAUSE_GRACE_ELAPSED,
        PAUSE_TIMEOUT,
        DEPARTURE_PASSED,
        UNRECOVERABLE,
        API_CANCEL,
        API_PAUSE,
        API_RESUME
    }
}
