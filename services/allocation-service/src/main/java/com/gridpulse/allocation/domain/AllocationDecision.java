package com.gridpulse.allocation.domain;

import jakarta.persistence.*;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "allocation_decisions")
public class AllocationDecision {

    public enum Outcome { CREATED, REJECTED_RETRYABLE, REJECTED_FINAL, ABORTED }

    @Id
    @Column(name = "allocation_id")
    private UUID allocationId;

    @Column(name = "session_id", nullable = false)
    private UUID sessionId;

    @Column(name = "attempt", nullable = false)
    private int attempt;

    @Enumerated(EnumType.STRING)
    @Column(name = "outcome", nullable = false)
    private Outcome outcome;

    @Column(name = "rejection_reason")
    private String rejectionReason;

    @Column(name = "charger_id")
    private UUID chargerId;

    @Column(name = "feeder_id")
    private UUID feederId;

    @Column(name = "reservation_id")
    private UUID reservationId;

    @Column(name = "proposed_kw", precision = 10, scale = 3)
    private BigDecimal proposedKw;

    @Column(name = "granted_kw", precision = 10, scale = 3)
    private BigDecimal grantedKw;

    @Column(name = "energy_requested_kwh", precision = 10, scale = 3)
    private BigDecimal energyRequestedKwh;

    @Column(name = "algorithm_version", nullable = false)
    private String algorithmVersion = "deadline-weighted-1";

    @Column(name = "decided_at", nullable = false, updatable = false)
    private Instant decidedAt;

    protected AllocationDecision() {}

    public static AllocationDecision created(UUID allocationId, UUID sessionId, int attempt,
                                              UUID chargerId, UUID feederId, UUID reservationId,
                                              BigDecimal proposedKw, BigDecimal grantedKw,
                                              BigDecimal energyKwh) {
        var d = new AllocationDecision();
        d.allocationId = allocationId;
        d.sessionId = sessionId;
        d.attempt = attempt;
        d.outcome = Outcome.CREATED;
        d.chargerId = chargerId;
        d.feederId = feederId;
        d.reservationId = reservationId;
        d.proposedKw = proposedKw;
        d.grantedKw = grantedKw;
        d.energyRequestedKwh = energyKwh;
        d.decidedAt = Instant.now();
        return d;
    }

    public static AllocationDecision rejected(UUID allocationId, UUID sessionId, int attempt,
                                               Outcome outcome, String reason) {
        var d = new AllocationDecision();
        d.allocationId = allocationId;
        d.sessionId = sessionId;
        d.attempt = attempt;
        d.outcome = outcome;
        d.rejectionReason = reason;
        d.decidedAt = Instant.now();
        return d;
    }

    // Getters
    public UUID getAllocationId() { return allocationId; }
    public UUID getSessionId() { return sessionId; }
    public int getAttempt() { return attempt; }
    public Outcome getOutcome() { return outcome; }
    public String getRejectionReason() { return rejectionReason; }
    public UUID getChargerId() { return chargerId; }
    public UUID getFeederId() { return feederId; }
    public UUID getReservationId() { return reservationId; }
    public BigDecimal getProposedKw() { return proposedKw; }
    public BigDecimal getGrantedKw() { return grantedKw; }
    public BigDecimal getEnergyRequestedKwh() { return energyRequestedKwh; }
    public String getAlgorithmVersion() { return algorithmVersion; }
    public Instant getDecidedAt() { return decidedAt; }
}
