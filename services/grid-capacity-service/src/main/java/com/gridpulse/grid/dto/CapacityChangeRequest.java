package com.gridpulse.grid.dto;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;

public record CapacityChangeRequest(
        @NotNull @DecimalMin("0") BigDecimal capacityKw,
        @NotNull String reason,
        Long expectedVersion
) {}
