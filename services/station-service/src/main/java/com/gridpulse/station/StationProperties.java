package com.gridpulse.station;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "gridpulse.station")
public record StationProperties(Integer heartbeatTimeoutSec) {
    public StationProperties {
        if (heartbeatTimeoutSec == null) heartbeatTimeoutSec = 15;
    }
}
