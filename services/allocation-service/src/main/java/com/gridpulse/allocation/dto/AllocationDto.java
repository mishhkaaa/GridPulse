package com.gridpulse.allocation.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record AllocationDto(
        UUID allocationId,
        UUID sessionId,
        int attempt,
        String outcome,
        String rejectionReason,
        UUID chargerId,
        UUID feederId,
        UUID reservationId,
        BigDecimal proposedPowerKw,
        BigDecimal grantedPowerKw,
        BigDecimal energyRequestedKwh,
        String algorithmVersion,
        Instant decidedAt
) {}
