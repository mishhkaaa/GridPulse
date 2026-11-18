package com.gridpulse.grid.dto;

import jakarta.validation.constraints.*;
import java.math.BigDecimal;
import java.util.UUID;

public record ReservationCreateRequest(
        @NotNull UUID requestId,
        @NotNull UUID sessionId,
        @NotNull UUID feederId,
        @NotNull @DecimalMin(value = "0", inclusive = false) BigDecimal requestedKw,
        @NotNull @DecimalMin(value = "0", inclusive = false) BigDecimal minKw,
        @NotNull @Min(0) @Max(100) Integer priority,
        @Min(5) @Max(300) Integer ttlSec
) {
    public int effectiveTtlSec() {
        return ttlSec != null ? ttlSec : 30;
    }
}
