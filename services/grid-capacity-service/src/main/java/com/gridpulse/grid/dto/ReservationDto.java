package com.gridpulse.grid.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record ReservationDto(
        UUID reservationId,
        UUID requestId,
        UUID sessionId,
        UUID feederId,
        BigDecimal grantedKw,
        BigDecimal minKw,
        int priority,
        String status,
        String releaseReason,
        Instant expiresAt,
        Instant confirmedAt,
        Instant createdAt
) {}
