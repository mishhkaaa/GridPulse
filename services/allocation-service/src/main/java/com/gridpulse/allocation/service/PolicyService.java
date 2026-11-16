package com.gridpulse.allocation.service;

import jakarta.persistence.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * Provides access to the allocation_policy table (single-row config).
 */
@Service
public class PolicyService {

    private final PolicyRepository repo;

    public PolicyService(PolicyRepository repo) {
        this.repo = repo;
    }

    @Transactional(readOnly = true)
    public PolicySnapshot getPolicy() {
        var p = repo.findById(1).orElseThrow(() -> new IllegalStateException("Policy row missing"));
        return new PolicySnapshot(
                p.getAlgorithm(),
                p.getUrgencyWeight(),
                p.getPriorityClassWeight(),
                p.getWaitTimeWeight(),
                p.getMinChargePowerKw(),
                p.getReservationTtlSec(),
                p.getMaxAttempts(),
                p.getRetryTickSec()
        );
    }

    @Transactional
    public PolicySnapshot updatePolicy(PolicySnapshot snapshot) {
        var p = repo.findById(1).orElseThrow();
        p.setAlgorithm(snapshot.algorithm());
        p.setUrgencyWeight(snapshot.urgencyWeight());
        p.setPriorityClassWeight(snapshot.priorityClassWeight());
        p.setWaitTimeWeight(snapshot.waitTimeWeight());
        p.setMinChargePowerKw(snapshot.minChargePowerKw());
        p.setReservationTtlSec(snapshot.reservationTtlSec());
        p.setMaxAttempts(snapshot.maxAttempts());
        p.setRetryTickSec(snapshot.retryTickSec());
        p.setUpdatedAt(Instant.now());
        repo.save(p);
        return snapshot;
    }

    public record PolicySnapshot(
            String algorithm,
            BigDecimal urgencyWeight,
            BigDecimal priorityClassWeight,
            BigDecimal waitTimeWeight,
            BigDecimal minChargePowerKw,
            int reservationTtlSec,
            int maxAttempts,
            int retryTickSec
    ) {}

    // Inner entity for the policy row
    @Entity
    @Table(name = "allocation_policy")
    public static class AllocationPolicyEntity {
        @Id private int id;
        @Column(name = "algorithm") private String algorithm;
        @Column(name = "urgency_weight", precision = 5, scale = 3) private BigDecimal urgencyWeight;
        @Column(name = "priority_class_weight", precision = 5, scale = 3) private BigDecimal priorityClassWeight;
        @Column(name = "wait_time_weight", precision = 5, scale = 3) private BigDecimal waitTimeWeight;
        @Column(name = "min_charge_power_kw", precision = 10, scale = 3) private BigDecimal minChargePowerKw;
        @Column(name = "reservation_ttl_sec") private int reservationTtlSec;
        @Column(name = "max_attempts") private int maxAttempts;
        @Column(name = "retry_tick_sec") private int retryTickSec;
        @Version @Column(name = "version") private long version;
        @Column(name = "updated_at") private Instant updatedAt;

        // Getters
        public int getId() { return id; }
        public String getAlgorithm() { return algorithm; }
        public BigDecimal getUrgencyWeight() { return urgencyWeight; }
        public BigDecimal getPriorityClassWeight() { return priorityClassWeight; }
        public BigDecimal getWaitTimeWeight() { return waitTimeWeight; }
        public BigDecimal getMinChargePowerKw() { return minChargePowerKw; }
        public int getReservationTtlSec() { return reservationTtlSec; }
        public int getMaxAttempts() { return maxAttempts; }
        public int getRetryTickSec() { return retryTickSec; }

        // Setters
        public void setAlgorithm(String algorithm) { this.algorithm = algorithm; }
        public void setUrgencyWeight(BigDecimal w) { this.urgencyWeight = w; }
        public void setPriorityClassWeight(BigDecimal w) { this.priorityClassWeight = w; }
        public void setWaitTimeWeight(BigDecimal w) { this.waitTimeWeight = w; }
        public void setMinChargePowerKw(BigDecimal w) { this.minChargePowerKw = w; }
        public void setReservationTtlSec(int v) { this.reservationTtlSec = v; }
        public void setMaxAttempts(int v) { this.maxAttempts = v; }
        public void setRetryTickSec(int v) { this.retryTickSec = v; }
        public void setUpdatedAt(Instant t) { this.updatedAt = t; }
    }

    public interface PolicyRepository extends org.springframework.data.jpa.repository.JpaRepository<AllocationPolicyEntity, Integer> {}
}
