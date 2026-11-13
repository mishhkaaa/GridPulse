package com.gridpulse.vehicle;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** API and persistence models of the Vehicle Service (contract: docs/contracts/openapi/vehicle-service.yaml). */
public final class VehicleModel {
    private VehicleModel() {}

    public enum ConnectorType { CCS2, TYPE2, CHADEMO }

    public enum PriorityClass { STANDARD, PRIORITY, EMERGENCY }

    /** Body of POST /vehicles. */
    public record VehicleCreate(
            @NotBlank @Size(min = 3, max = 20) @Pattern(regexp = "^[A-Za-z0-9][A-Za-z0-9 -]*$", message = "letters, digits, space and dash only") String registrationNumber,
            @NotNull @DecimalMin(value = "0", inclusive = false) @DecimalMax("250") BigDecimal batteryCapacityKwh,
            @NotNull @DecimalMin(value = "0", inclusive = false) @DecimalMax("350") BigDecimal maxChargePowerKw,
            @NotNull ConnectorType connectorType,
            PriorityClass priorityClass) {

        /** Normalised, canonical form used for hashing and persistence. */
        public VehicleCreate normalized() {
            return new VehicleCreate(registrationNumber.trim().toUpperCase(), batteryCapacityKwh.setScale(3, java.math.RoundingMode.HALF_UP),
                    maxChargePowerKw.setScale(3, java.math.RoundingMode.HALF_UP), connectorType,
                    priorityClass == null ? PriorityClass.STANDARD : priorityClass);
        }
    }

    /** Body of PUT /vehicles/{id}: full replacement guarded by the optimistic-lock version. */
    public record VehicleUpdate(
            @NotBlank @Size(min = 3, max = 20) @Pattern(regexp = "^[A-Za-z0-9][A-Za-z0-9 -]*$", message = "letters, digits, space and dash only") String registrationNumber,
            @NotNull @DecimalMin(value = "0", inclusive = false) @DecimalMax("250") BigDecimal batteryCapacityKwh,
            @NotNull @DecimalMin(value = "0", inclusive = false) @DecimalMax("350") BigDecimal maxChargePowerKw,
            @NotNull ConnectorType connectorType,
            PriorityClass priorityClass,
            @NotNull Long version) {
        public VehicleCreate asCreate() {
            return new VehicleCreate(registrationNumber, batteryCapacityKwh, maxChargePowerKw, connectorType, priorityClass).normalized();
        }
    }

    public record Vehicle(UUID vehicleId, String registrationNumber, BigDecimal batteryCapacityKwh, BigDecimal maxChargePowerKw,
                          ConnectorType connectorType, PriorityClass priorityClass, long version, Instant createdAt) {}

    public record VehiclePage(List<Vehicle> items, int page, int size, long totalItems, int totalPages) {}

    /** Event payloads (docs/contracts/events/schemas/vehicle.*.v1.schema.json). */
    public record VehicleRegisteredPayload(UUID vehicleId, String registrationNumber, BigDecimal batteryCapacityKwh,
                                           BigDecimal maxChargePowerKw, ConnectorType connectorType, PriorityClass priorityClass) {}

    public record VehicleUpdatedPayload(UUID vehicleId, long version, String registrationNumber, BigDecimal batteryCapacityKwh,
                                        BigDecimal maxChargePowerKw, ConnectorType connectorType, PriorityClass priorityClass) {}
}
