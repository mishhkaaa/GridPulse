package com.gridpulse.grid.dto;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;

public record FeederCreateRequest(
        @NotBlank String name,
        @NotNull @DecimalMin("0") BigDecimal capacityKw
) {}
