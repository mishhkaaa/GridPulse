package com.gridpulse.grid.domain;

import jakarta.persistence.*;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * Feeder entity — the capacity pool aggregate root.
 * Critical: reserved_kw must never exceed capacity_kw (INV-1).
 * All mutations use SELECT ... FOR UPDATE on this row (ADR-0004).
 */
@Entity
@Table(name = "feeders")
public class Feeder {

    @Id
    @Column(name = "feeder_id")
    private UUID feederId;

    @Column(name = "name", nullable = false)
    private String name;

    @Column(name = "capacity_kw", nullable = false, precision = 10, scale = 3)
    private BigDecimal capacityKw;

    /** Maintained counter: sum of HELD+CONFIRMED granted_kw. Never set directly—use addReserved/subtractReserved. */
    @Column(name = "reserved_kw", nullable = false, precision = 10, scale = 3)
    private BigDecimal reservedKw = BigDecimal.ZERO;

    @Version
    @Column(name = "version", nullable = false)
    private long version;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected Feeder() {}

    public static Feeder create(UUID feederId, String name, BigDecimal capacityKw) {
        var feeder = new Feeder();
        feeder.feederId = feederId;
        feeder.name = name;
        feeder.capacityKw = capacityKw;
        feeder.reservedKw = BigDecimal.ZERO;
        feeder.createdAt = Instant.now();
        feeder.updatedAt = Instant.now();
        return feeder;
    }

    public BigDecimal availableKw() {
        return capacityKw.subtract(reservedKw);
    }

    public void addReserved(BigDecimal kw) {
        this.reservedKw = this.reservedKw.add(kw);
        this.updatedAt = Instant.now();
    }

    public void subtractReserved(BigDecimal kw) {
        this.reservedKw = this.reservedKw.subtract(kw);
        if (this.reservedKw.compareTo(BigDecimal.ZERO) < 0) {
            this.reservedKw = BigDecimal.ZERO;
        }
        this.updatedAt = Instant.now();
    }

    public void setCapacityKw(BigDecimal newCapacity) {
        this.capacityKw = newCapacity;
        this.updatedAt = Instant.now();
    }

    // Getters
    public UUID getFeederId() { return feederId; }
    public String getName() { return name; }
    public BigDecimal getCapacityKw() { return capacityKw; }
    public BigDecimal getReservedKw() { return reservedKw; }
    public long getVersion() { return version; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
}
