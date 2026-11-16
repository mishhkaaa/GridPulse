package com.gridpulse.allocation.algorithm;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Immutable output of the allocation algorithm.
 * Either a successful proposal or a rejection.
 */
public record AllocationProposal(
        boolean feasible,
        UUID chargerId,
        UUID feederId,
        BigDecimal requestedKw,
        BigDecimal minKw,
        BigDecimal energyRequestedKwh,
        int priority,
        String rejectionReason,
        boolean retryable
) {
    public static AllocationProposal success(UUID chargerId, UUID feederId,
                                              BigDecimal requestedKw, BigDecimal minKw,
                                              BigDecimal energyKwh, int priority) {
        return new AllocationProposal(true, chargerId, feederId, requestedKw, minKw,
                energyKwh, priority, null, false);
    }

    public static AllocationProposal reject(String reason, boolean retryable) {
        return new AllocationProposal(false, null, null,
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, 0, reason, retryable);
    }
}
