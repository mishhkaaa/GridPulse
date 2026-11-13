package com.gridpulse.metering;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "gridpulse.metering")
public record MeteringProperties(Long progressMinIntervalMs, Integer retentionDays, Double maxPowerKw, Integer loadTtlSec) {
    public MeteringProperties {
        if (progressMinIntervalMs == null) progressMinIntervalMs = 2000L;
        if (retentionDays == null) retentionDays = 7;
        if (maxPowerKw == null) maxPowerKw = 1000.0;
        if (loadTtlSec == null) loadTtlSec = 30;
    }
}
