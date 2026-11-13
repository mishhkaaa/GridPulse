package com.gridpulse.incident;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** gridpulse.incident.* (defaults here mirror application.yml so tests and bare contexts behave identically). */
@ConfigurationProperties(prefix = "gridpulse.incident")
public record IncidentProperties(Integer telemetrySilentAfterSec, Integer telemetryCooldownSec, Double systemicSilenceRatio,
                                 Integer systemicSilenceMinSessions, Integer escalationAfterSec, Reconciliation reconciliation, Targets targets) {

    public record Reconciliation(Boolean enabled, Long intervalMs, Long initialDelayMs, Integer maxItemsPerCheck, Integer stuckReservedAfterSec) {
        public Reconciliation {
            if (enabled == null) enabled = true;
            if (intervalMs == null) intervalMs = 60_000L;
            if (initialDelayMs == null) initialDelayMs = 30_000L;
            if (maxItemsPerCheck == null) maxItemsPerCheck = 2000;
            if (stuckReservedAfterSec == null) stuckReservedAfterSec = 120;
        }
    }

    public record Targets(String gridUrl, String sessionUrl, String stationUrl, Integer connectTimeoutMs, Integer readTimeoutMs) {
        public Targets {
            if (gridUrl == null) gridUrl = "http://localhost:8083";
            if (sessionUrl == null) sessionUrl = "http://localhost:8085";
            if (stationUrl == null) stationUrl = "http://localhost:8082";
            if (connectTimeoutMs == null) connectTimeoutMs = 300;
            if (readTimeoutMs == null) readTimeoutMs = 2000;
        }
    }

    public IncidentProperties {
        if (telemetrySilentAfterSec == null) telemetrySilentAfterSec = 30;
        if (telemetryCooldownSec == null) telemetryCooldownSec = 30;
        if (systemicSilenceRatio == null) systemicSilenceRatio = 0.8;
        if (systemicSilenceMinSessions == null) systemicSilenceMinSessions = 3;
        if (escalationAfterSec == null) escalationAfterSec = 300;
        if (reconciliation == null) reconciliation = new Reconciliation(null, null, null, null, null);
        if (targets == null) targets = new Targets(null, null, null, null, null);
    }
}
