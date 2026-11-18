package com.gridpulse.allocation.domain;

import jakarta.persistence.*;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** Read model for vehicles, populated from vehicle.registered / vehicle.updated events. */
@Entity
@Table(name = "vehicle_profiles")
public class VehicleProfile {

    @Id
    @Column(name = "vehicle_id")
    private UUID vehicleId;

    @Column(name = "battery_capacity_kwh", nullable = false, precision = 10, scale = 3)
    private BigDecimal batteryCapacityKwh;

    @Column(name = "max_charge_power_kw", nullable = false, precision = 10, scale = 3)
    private BigDecimal maxChargePowerKw;

    @Column(name = "connector_type", nullable = false)
    private String connectorType;

    @Column(name = "priority_class", nullable = false)
    private String priorityClass;

    @Version
    @Column(name = "version", nullable = false)
    private long version;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected VehicleProfile() {}

    public static VehicleProfile create(UUID vehicleId, BigDecimal batteryKwh,
                                         BigDecimal maxKw, String connector, String priority) {
        var v = new VehicleProfile();
        v.vehicleId = vehicleId;
        v.batteryCapacityKwh = batteryKwh;
        v.maxChargePowerKw = maxKw;
        v.connectorType = connector;
        v.priorityClass = priority;
        v.updatedAt = Instant.now();
        return v;
    }

    public void update(BigDecimal batteryKwh, BigDecimal maxKw, String connector, String priority) {
        this.batteryCapacityKwh = batteryKwh;
        this.maxChargePowerKw = maxKw;
        this.connectorType = connector;
        this.priorityClass = priority;
        this.updatedAt = Instant.now();
    }

    public UUID getVehicleId() { return vehicleId; }
    public BigDecimal getBatteryCapacityKwh() { return batteryCapacityKwh; }
    public BigDecimal getMaxChargePowerKw() { return maxChargePowerKw; }
    public String getConnectorType() { return connectorType; }
    public String getPriorityClass() { return priorityClass; }
    public long getVersion() { return version; }
    public Instant getUpdatedAt() { return updatedAt; }
}
