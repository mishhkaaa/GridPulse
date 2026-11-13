package com.gridpulse.platform.messaging;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** gridpulse.outbox.* - enabled=false lets a context run without the relay (e.g. unit-style tests). */
@ConfigurationProperties(prefix = "gridpulse.outbox")
public record OutboxProperties(Boolean enabled, Integer batchSize, Long pollMs, Long sendTimeoutMs) {
    public OutboxProperties {
        if (enabled == null) enabled = true;
        if (batchSize == null) batchSize = 100;
        if (pollMs == null) pollMs = 200L;
        if (sendTimeoutMs == null) sendTimeoutMs = 10_000L;
    }
}
