package com.gridpulse.allocation.domain;

import jakarta.persistence.*;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** Read model for chargers, populated from station.registered / charger.* events. */
@Entity
@Table(name = "charger_profiles")
public class ChargerProfile {

    @Id
    @Column(name = "charger_id")
    private UUID chargerId;

    @Column(name = "station_id", nullable = false)
    private UUID stationId;

    @Column(name = "feeder_id", nullable = false)
    private UUID feederId;

    @Column(name = "max_power_kw", nullable = false, precision = 10, scale = 3)
    private BigDecimal maxPowerKw;

    @Column(name = "connector_type", nullable = false)
    private String connectorType;

    @Column(name = "status", nullable = false)
    private String status = "AVAILABLE";

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected ChargerProfile() {}

    public static ChargerProfile create(UUID chargerId, UUID stationId, UUID feederId,
                                         BigDecimal maxKw, String connector) {
        var c = new ChargerProfile();
        c.chargerId = chargerId;
        c.stationId = stationId;
        c.feederId = feederId;
        c.maxPowerKw = maxKw;
        c.connectorType = connector;
        c.status = "AVAILABLE";
        c.updatedAt = Instant.now();
        return c;
    }

    public void setStatus(String status) {
        this.status = status;
        this.updatedAt = Instant.now();
    }

    public boolean isAvailable() { return "AVAILABLE".equals(status); }

    public UUID getChargerId() { return chargerId; }
    public UUID getStationId() { return stationId; }
    public UUID getFeederId() { return feederId; }
    public BigDecimal getMaxPowerKw() { return maxPowerKw; }
    public String getConnectorType() { return connectorType; }
    public String getStatus() { return status; }
    public Instant getUpdatedAt() { return updatedAt; }
}
