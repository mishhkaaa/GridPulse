package com.gridpulse.allocation.domain;

import jakarta.persistence.*;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "allocation_requests")
public class AllocationRequest {

    public enum State { PENDING, WAITING, ALLOCATED, DONE, ABORTED }

    @Id
    @Column(name = "session_id")
    private UUID sessionId;

    @Column(name = "vehicle_id", nullable = false)
    private UUID vehicleId;

    @Column(name = "station_id")
    private UUID stationId;

    @Column(name = "initial_soc", nullable = false, precision = 5, scale = 2)
    private BigDecimal initialSoc;

    @Column(name = "target_soc", nullable = false, precision = 5, scale = 2)
    private BigDecimal targetSoc;

    @Column(name = "departure_at", nullable = false)
    private Instant departureAt;

    @Column(name = "attempt", nullable = false)
    private int attempt = 1;

    @Column(name = "try_no", nullable = false)
    private int tryNo = 1;

    @Enumerated(EnumType.STRING)
    @Column(name = "state", nullable = false)
    private State state = State.PENDING;

    @Column(name = "last_rejection")
    private String lastRejection;

    @Column(name = "priority_score", precision = 10, scale = 3)
    private BigDecimal priorityScore;

    @Column(name = "waiting_since")
    private Instant waitingSince;

    @Version
    @Column(name = "version", nullable = false)
    private long version;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected AllocationRequest() {}

    public static AllocationRequest create(UUID sessionId, UUID vehicleId, UUID stationId,
                                            BigDecimal initialSoc, BigDecimal targetSoc,
                                            Instant departureAt, int attempt) {
        var r = new AllocationRequest();
        r.sessionId = sessionId;
        r.vehicleId = vehicleId;
        r.stationId = stationId;
        r.initialSoc = initialSoc;
        r.targetSoc = targetSoc;
        r.departureAt = departureAt;
        r.attempt = attempt;
        r.state = State.PENDING;
        r.createdAt = Instant.now();
        r.updatedAt = Instant.now();
        return r;
    }

    public void markAllocated() {
        this.state = State.ALLOCATED;
        this.updatedAt = Instant.now();
    }

    public void markWaiting(String rejectionReason) {
        this.state = State.WAITING;
        this.lastRejection = rejectionReason;
        this.waitingSince = this.waitingSince == null ? Instant.now() : this.waitingSince;
        this.updatedAt = Instant.now();
    }

    public void markDone() {
        this.state = State.DONE;
        this.updatedAt = Instant.now();
    }

    public void markAborted() {
        this.state = State.ABORTED;
        this.updatedAt = Instant.now();
    }

    /** Start allocation round {@code attempt}: same request, fresh state (the previous round's rejection/wait no longer applies). */
    public void startNewAttempt(int attempt) {
        this.attempt = attempt;
        this.tryNo = 1;
        this.state = State.PENDING;
        this.lastRejection = null;
        this.waitingSince = null;
        this.updatedAt = Instant.now();
    }

    public void incrementAttempt() {
        this.attempt++;
        this.tryNo = 1;
        this.updatedAt = Instant.now();
    }

    public void incrementTryNo() {
        this.tryNo++;
        this.updatedAt = Instant.now();
    }

    // Getters
    public UUID getSessionId() { return sessionId; }
    public UUID getVehicleId() { return vehicleId; }
    public UUID getStationId() { return stationId; }
    public BigDecimal getInitialSoc() { return initialSoc; }
    public BigDecimal getTargetSoc() { return targetSoc; }
    public Instant getDepartureAt() { return departureAt; }
    public int getAttempt() { return attempt; }
    public int getTryNo() { return tryNo; }
    public State getState() { return state; }
    public String getLastRejection() { return lastRejection; }
    public BigDecimal getPriorityScore() { return priorityScore; }
    public Instant getWaitingSince() { return waitingSince; }
    public long getVersion() { return version; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public void setPriorityScore(BigDecimal score) {
        this.priorityScore = score;
        this.updatedAt = Instant.now();
    }
}
