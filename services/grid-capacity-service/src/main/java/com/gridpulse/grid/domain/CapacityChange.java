package com.gridpulse.grid.domain;

import jakarta.persistence.*;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** Append-only audit log entry for feeder capacity changes. */
@Entity
@Table(name = "capacity_changes")
public class CapacityChange {

    @Id
    @Column(name = "change_id")
    private UUID changeId;

    @Column(name = "feeder_id", nullable = false)
    private UUID feederId;

    @Column(name = "previous_kw", nullable = false, precision = 10, scale = 3)
    private BigDecimal previousKw;

    @Column(name = "new_kw", nullable = false, precision = 10, scale = 3)
    private BigDecimal newKw;

    @Column(name = "reason", nullable = false)
    private String reason;

    @Column(name = "committed_after_kw", nullable = false, precision = 10, scale = 3)
    private BigDecimal committedAfterKw;

    @Column(name = "curtailed", nullable = false)
    private boolean curtailed;

    @Column(name = "at", nullable = false, updatable = false)
    private Instant at;

    protected CapacityChange() {}

    public static CapacityChange create(UUID feederId, BigDecimal previousKw, BigDecimal newKw,
                                        String reason, BigDecimal committedAfterKw, boolean curtailed) {
        var cc = new CapacityChange();
        cc.changeId = UUID.randomUUID();
        cc.feederId = feederId;
        cc.previousKw = previousKw;
        cc.newKw = newKw;
        cc.reason = reason;
        cc.committedAfterKw = committedAfterKw;
        cc.curtailed = curtailed;
        cc.at = Instant.now();
        return cc;
    }

    public UUID getChangeId() { return changeId; }
    public UUID getFeederId() { return feederId; }
    public BigDecimal getPreviousKw() { return previousKw; }
    public BigDecimal getNewKw() { return newKw; }
    public String getReason() { return reason; }
    public BigDecimal getCommittedAfterKw() { return committedAfterKw; }
    public boolean isCurtailed() { return curtailed; }
    public Instant getAt() { return at; }
}
