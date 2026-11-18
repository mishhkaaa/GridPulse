package com.gridpulse.allocation.dto;

import java.time.Instant;
import java.util.UUID;

public record QueuedRequestDto(
        UUID sessionId,
        int attempt,
        double priorityScore,
        Instant waitingSince,
        Instant departureAt,
        String lastRejectionReason
) {}
