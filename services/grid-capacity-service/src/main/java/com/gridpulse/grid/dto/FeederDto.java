package com.gridpulse.grid.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record FeederDto(
        UUID feederId,
        String name,
        BigDecimal capacityKw,
        BigDecimal committedKw,
        BigDecimal availableKw,
        long version,
        Instant updatedAt
) {}
