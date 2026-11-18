package com.gridpulse.grid.dto;

import java.math.BigDecimal;
import java.util.UUID;

public record FeederAuditDto(
        UUID feederId,
        BigDecimal capacityKw,
        BigDecimal storedCommittedKw,
        BigDecimal recomputedCommittedKw,
        boolean consistent
) {}
