package com.gridpulse.grid.domain;

import jakarta.persistence.*;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * Reservation entity — holds capacity on a Feeder for one session.
 * Lifecycle: HELD -> CONFIRMED -> RELEASED.
 * INV-2: at most one HELD/CONFIRMED reservation per session (enforced by DB partial unique index).
 */
@Entity
@Table(name = "reservations")
public class Reservation {

    public enum Status { HELD, CONFIRMED, RELEASED }

    public enum ReleaseReason {
        SESSION_ENDED, EXPIRED, REVOKED_CAPACITY, ALLOCATION_ABORTED, MANUAL_RECONCILIATION
    }

    @Id
    @Column(name = "reservation_id")
    private UUID reservationId;

    @Column(name = "request_id", nullable = false, unique = true)
    private UUID requestId;

    @Column(name = "session_id", nullable = false)
    private UUID sessionId;

    @Column(name = "feeder_id", nullable = false)
    private UUID feederId;

    @Column(name = "granted_kw", nullable = false, precision = 10, scale = 3)
    private BigDecimal grantedKw;

    @Column(name = "min_kw", nullable = false, precision = 10, scale = 3)
    private BigDecimal minKw;

    @Column(name = "priority", nullable = false)
    private int priority;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private Status status;

    @Column(name = "release_reason")
    private String releaseReason;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    @Column(name = "confirmed_at")
    private Instant confirmedAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "released_at")
    private Instant releasedAt;

    protected Reservation() {}

    public static Reservation create(UUID reservationId, UUID requestId, UUID sessionId,
                                     UUID feederId, BigDecimal grantedKw, BigDecimal minKw,
                                     int priority, Instant expiresAt) {
        var r = new Reservation();
        r.reservationId = reservationId;
        r.requestId = requestId;
        r.sessionId = sessionId;
        r.feederId = feederId;
        r.grantedKw = grantedKw;
        r.minKw = minKw;
        r.priority = priority;
        r.status = Status.HELD;
        r.expiresAt = expiresAt;
        r.createdAt = Instant.now();
        return r;
    }

    public boolean isActive() {
        return status == Status.HELD || status == Status.CONFIRMED;
    }

    public boolean isExpired(Instant now) {
        return expiresAt.isBefore(now) || expiresAt.equals(now);
    }

    /**
     * Sentinel stored in expires_at (NOT NULL) for CONFIRMED reservations, which have no TTL. NOT Instant.MAX: java.sql.Timestamp.from(Instant.MAX)
     * overflows, so persisting it made every confirm fail (found by TC-G-05/06 on the first real run). Year 9999 is representable by JDBC and PostgreSQL.
     */
    public static final Instant NO_EXPIRY = Instant.parse("9999-12-31T23:59:59Z");

    public boolean hasExpiry() { return !NO_EXPIRY.equals(expiresAt); }

    public void confirm(Instant now) {
        if (status == Status.CONFIRMED) return; // idempotent
        this.status = Status.CONFIRMED;
        this.confirmedAt = now;
        this.expiresAt = NO_EXPIRY; // CONFIRMED has no TTL
    }

    public void release(ReleaseReason reason, Instant now) {
        if (status == Status.RELEASED) return; // idempotent
        this.status = Status.RELEASED;
        this.releaseReason = reason.name();
        this.releasedAt = now;
    }

    public void adjustGrantedKw(BigDecimal newGrantedKw) {
        this.grantedKw = newGrantedKw;
    }

    // Getters
    public UUID getReservationId() { return reservationId; }
    public UUID getRequestId() { return requestId; }
    public UUID getSessionId() { return sessionId; }
    public UUID getFeederId() { return feederId; }
    public BigDecimal getGrantedKw() { return grantedKw; }
    public BigDecimal getMinKw() { return minKw; }
    public int getPriority() { return priority; }
    public Status getStatus() { return status; }
    public String getReleaseReason() { return releaseReason; }
    public Instant getExpiresAt() { return expiresAt; }
    public Instant getConfirmedAt() { return confirmedAt; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getReleasedAt() { return releasedAt; }
}
