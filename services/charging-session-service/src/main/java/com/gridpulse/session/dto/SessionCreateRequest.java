package com.gridpulse.session.dto;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record SessionCreateRequest(
        @NotNull UUID vehicleId,
        UUID stationId,
        @NotNull @DecimalMin("0") @DecimalMax("100") BigDecimal initialSocPercent,
        @NotNull @DecimalMin("0") @DecimalMax("100") BigDecimal targetSocPercent,
        @NotNull Instant departureAt
) {}
