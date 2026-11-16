package com.gridpulse.allocation.dto;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.math.BigDecimal;

public record PolicyDto(
        @NotBlank String algorithm,
        @NotNull @Positive BigDecimal urgencyWeight,
        @NotNull @Positive BigDecimal priorityClassWeight,
        @NotNull @Positive BigDecimal waitTimeWeight,
        @NotNull @Positive BigDecimal minChargePowerKw,
        @Min(5) int reservationTtlSec,
        @Min(1) int maxAttempts,
        @Min(1) int retryTickSec
) {}
