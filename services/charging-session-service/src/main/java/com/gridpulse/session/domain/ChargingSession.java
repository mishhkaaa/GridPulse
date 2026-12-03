package com.gridpulse.session.domain;

import com.gridpulse.session.exception.InvalidStateTransitionException;
import jakarta.persistence.*;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * Charging session aggregate root.
 * The ONLY entry point for state changes is {@link #transition(SessionStatus, SessionStatus.TransitionTrigger, String, UUID)}.
 * No other service writes the status column (INV-5).
 * Doc: docs/architecture/05-consistency-and-transactions.md §3
 */
@Entity
@Table(name = "charging_sessions")
public class ChargingSession {

    @Id
    @Column(name = "session_id")
    private UUID sessionId;

    @Column(name = "vehicle_id", nullable = false)
    private UUID vehicleId;

    @Column(name = "station_id")
    private UUID stationId;

    @Column(name = "charger_id")
    private UUID chargerId;

    @Column(name = "feeder_id")
    private UUID feederId;

    @Column(name = "reservation_id")
    private UUID reservationId;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private SessionStatus status;

    @Column(name = "status_reason")
    private String statusReason;

    @Column(name = "initial_soc_percent", nullable = false, precision = 5, scale = 2)
    private BigDecimal initialSocPercent;

    @Column(name = "target_soc_percent", nullable = false, precision = 5, scale = 2)
    private BigDecimal targetSocPercent;

    @Column(name = "current_soc_percent", nullable = false, precision = 5, scale = 2)
    private BigDecimal currentSocPercent;

    @Column(name = "energy_requested_kwh", precision = 10, scale = 3)
    private BigDecimal energyRequestedKwh;

    @Column(name = "delivered_energy_kwh", nullable = false, precision = 10, scale = 3)
    private BigDecimal deliveredEnergyKwh = BigDecimal.ZERO;

    @Column(name = "allocated_power_kw", precision = 10, scale = 3)
    private BigDecimal allocatedPowerKw;

    @Column(name = "departure_at", nullable = false)
    private Instant departureAt;

    @Column(name = "attempt", nullable = false)
    private int attempt = 1;

    @Column(name = "paused_at")
    private Instant pausedAt;

    @Version
    @Column(name = "version", nullable = false)
    private long version;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Column(name = "started_at")
    private Instant startedAt;

    @Column(name = "ended_at")
    private Instant endedAt;

    protected ChargingSession() {}

    public static ChargingSession create(UUID sessionId, UUID vehicleId, UUID stationId,
                                          BigDecimal initialSoc, BigDecimal targetSoc,
                                          Instant departureAt) {
        var s = new ChargingSession();
        s.sessionId = sessionId;
        s.vehicleId = vehicleId;
        s.stationId = stationId;
        s.status = SessionStatus.REQUESTED;
        s.initialSocPercent = initialSoc;
        s.targetSocPercent = targetSoc;
        s.currentSocPercent = initialSoc;
        s.departureAt = departureAt;
        s.deliveredEnergyKwh = BigDecimal.ZERO;
        s.createdAt = Instant.now();
        s.updatedAt = Instant.now();
        return s;
    }

    /**
     * The single transition function. Enforces the allowed-transition table (INV-5).
     * Throws {@link InvalidStateTransitionException} for forbidden transitions.
     */
    public SessionTransition transition(SessionStatus to,
                                         SessionStatus.TransitionTrigger trigger,
                                         String reason,
                                         UUID causationId) {
        if (!status.canTransitionTo(to, trigger)) {
            throw new InvalidStateTransitionException(status, to, trigger);
        }
        var from = this.status;
        this.status = to;
        this.statusReason = reason;
        this.updatedAt = Instant.now();

        // Side effects per transition
        switch (to) {
            case CHARGING -> {
                if (startedAt == null) startedAt = Instant.now();
                pausedAt = null;
            }
            case PAUSED    -> { if (pausedAt == null) pausedAt = Instant.now(); }
            case WAITING   -> {
                // The attempt number identifies ONE allocation round (docs/architecture/05 section 3.2). It rises only when a HELD allocation is lost
                // (RESERVED/CHARGING/PAUSED -> WAITING) and a new round is requested. A retryable rejection (REQUESTED/WAITING -> WAITING) is the SAME
                // round: Allocation keeps working on it, so bumping here made Session discard every later allocation.created/rejected as "stale".
                if (from == SessionStatus.RESERVED || from == SessionStatus.CHARGING || from == SessionStatus.PAUSED) attempt++;
                pausedAt = null; reservationId = null; chargerId = null; feederId = null; allocatedPowerKw = null;
            }
            case COMPLETED, FAILED, CANCELLED -> endedAt = Instant.now();
        }

        return new SessionTransition(sessionId, from, to, trigger.name(), reason, causationId, updatedAt);
    }

    /** Apply allocation result including the station (contract: allocation.created carries stationId; charging.started requires it). */
    public void applyAllocation(UUID stationId, UUID chargerId, UUID feederId, UUID reservationId,
                                 BigDecimal allocatedKw, BigDecimal energyKwh) {
        if (stationId != null) this.stationId = stationId;
        applyAllocation(chargerId, feederId, reservationId, allocatedKw, energyKwh);
    }

    /** Apply allocation result when moving to RESERVED. */
    public void applyAllocation(UUID chargerId, UUID feederId, UUID reservationId,
                                 BigDecimal allocatedKw, BigDecimal energyKwh) {
        this.chargerId = chargerId;
        this.feederId = feederId;
        this.reservationId = reservationId;
        this.allocatedPowerKw = allocatedKw;
        this.energyRequestedKwh = energyKwh;
        this.updatedAt = Instant.now();
    }

    /** Update delivered energy from meter progress. */
    public void updateProgress(BigDecimal deliveredKwh, BigDecimal currentSoc) {
        this.deliveredEnergyKwh = deliveredKwh;
        this.currentSocPercent = currentSoc;
        this.updatedAt = Instant.now();
    }

    /** Update allocated kW from grid.reservation.adjusted. */
    public void updateAllocatedPower(BigDecimal newKw) {
        this.allocatedPowerKw = newKw;
        this.updatedAt = Instant.now();
    }

    public boolean targetReached(BigDecimal deliveredKwh, BigDecimal currentSoc) {
        if (energyRequestedKwh != null && deliveredKwh.compareTo(energyRequestedKwh) >= 0) return true;
        return currentSoc.compareTo(targetSocPercent) >= 0;
    }

    // Getters
    public UUID getSessionId() { return sessionId; }
    public UUID getVehicleId() { return vehicleId; }
    public UUID getStationId() { return stationId; }
    public UUID getChargerId() { return chargerId; }
    public UUID getFeederId() { return feederId; }
    public UUID getReservationId() { return reservationId; }
    public SessionStatus getStatus() { return status; }
    public String getStatusReason() { return statusReason; }
    public BigDecimal getInitialSocPercent() { return initialSocPercent; }
    public BigDecimal getTargetSocPercent() { return targetSocPercent; }
    public BigDecimal getCurrentSocPercent() { return currentSocPercent; }
    public BigDecimal getEnergyRequestedKwh() { return energyRequestedKwh; }
    public BigDecimal getDeliveredEnergyKwh() { return deliveredEnergyKwh; }
    public BigDecimal getAllocatedPowerKw() { return allocatedPowerKw; }
    public Instant getDepartureAt() { return departureAt; }
    public int getAttempt() { return attempt; }
    public Instant getPausedAt() { return pausedAt; }
    public long getVersion() { return version; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public Instant getStartedAt() { return startedAt; }
    public Instant getEndedAt() { return endedAt; }
}
