package com.gridpulse.station;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** API and persistence models (contract: docs/contracts/openapi/station-service.yaml). */
public final class StationModel {
    private StationModel() {}

    public enum ConnectorType { CCS2, TYPE2, CHADEMO }
    public enum StationStatus { ONLINE, OFFLINE }
    public enum OfflineReason { HEARTBEAT_TIMEOUT, MANUAL, FAULT }
    public enum FaultReason { HARDWARE_FAULT, TELEMETRY_SILENT, DISCONNECTED }
    /** Derived, never stored: FAULTED if faulted; OFFLINE if the station is offline; OCCUPIED if an active claim exists; else AVAILABLE. */
    public enum ChargerStatus { AVAILABLE, OCCUPIED, FAULTED, OFFLINE }
    public enum ClaimStatus { HELD, CONFIRMED, RELEASED }

    public record ChargerCreate(
            @NotNull @DecimalMin(value = "0", inclusive = false) @DecimalMax("350") BigDecimal maxPowerKw,
            @NotNull ConnectorType connectorType) {}

    public record StationCreate(
            @NotBlank @Size(max = 80) String name,
            @NotNull UUID feederId,
            @NotEmpty @Size(max = 50) List<@Valid @NotNull ChargerCreate> chargers) {}

    public record Charger(UUID chargerId, UUID stationId, BigDecimal maxPowerKw, ConnectorType connectorType, ChargerStatus status) {}

    public record Station(UUID stationId, String name, UUID feederId, StationStatus status, List<Charger> chargers, Instant createdAt) {}

    public record StationPage(List<Station> items, int page, int size, long totalItems, int totalPages) {}

    public record FaultRequest(FaultReason reason) {}

    public record ClaimCreate(@NotNull UUID sessionId, @Min(5) @Max(600) Integer ttlSec) {}

    public record Claim(UUID chargerId, UUID sessionId, ClaimStatus status, Instant expiresAt, Instant createdAt) {}

    public record ClaimPage(List<Claim> items, int page, int size, long totalItems, int totalPages) {}

    // ---- event payloads (docs/contracts/events/schemas) ----
    public record ChargerRef(UUID chargerId, BigDecimal maxPowerKw, ConnectorType connectorType) {}
    public record StationRegisteredPayload(UUID stationId, String name, UUID feederId, List<ChargerRef> chargers) {}
    public record StationOfflinePayload(UUID stationId, UUID feederId, OfflineReason reason, Instant detectedAt, List<UUID> affectedChargerIds) {}
    public record StationOnlinePayload(UUID stationId, UUID feederId, Instant recoveredAt) {}
    public record ChargerFaultedPayload(UUID chargerId, UUID stationId, FaultReason reason, Instant detectedAt) {}
    public record ChargerRecoveredPayload(UUID chargerId, UUID stationId, Instant recoveredAt) {}
}
