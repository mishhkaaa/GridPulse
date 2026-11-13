package com.gridpulse.metering;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Measured load per feeder in Redis (ADR-0010): HASH {@code load:<feederId>}, field = sessionId, value = "powerKw|epochMs",
 * key TTL refreshed on every write. Ephemeral and rebuildable from session_meter_state; every method fails soft.
 */
@Component
public class LoadCache {
    private static final Logger log = LoggerFactory.getLogger(LoadCache.class);
    private final StringRedisTemplate redis;
    private final MeteringProperties props;
    private final Counter errors;

    public LoadCache(StringRedisTemplate redis, MeteringProperties props, MeterRegistry registry) {
        this.redis = redis;
        this.props = props;
        this.errors = Counter.builder("gridpulse_redis_errors_total").tag("use", "feeder-load").register(registry);
    }

    static String key(UUID feederId) { return "load:" + feederId; }

    public void put(UUID feederId, UUID sessionId, double powerKw, Instant at) {
        try {
            redis.opsForHash().put(key(feederId), sessionId.toString(), powerKw + "|" + at.toEpochMilli());
            redis.expire(key(feederId), Duration.ofSeconds(props.loadTtlSec()));
        } catch (Exception e) {
            errors.increment();
            log.debug("feeder load cache write skipped: {}", e.toString());
        }
    }

    public void remove(UUID feederId, UUID sessionId) {
        try {
            redis.opsForHash().delete(key(feederId), sessionId.toString());
        } catch (Exception e) {
            errors.increment();
        }
    }

    public record Load(double measuredKw, int activeSessions) {}

    /** Sum of entries younger than the TTL; empty if Redis is unavailable (caller falls back to PostgreSQL and marks the answer stale). */
    public Optional<Load> read(UUID feederId, Instant now) {
        try {
            Map<Object, Object> m = redis.opsForHash().entries(key(feederId));
            double sum = 0;
            int n = 0;
            long min = now.toEpochMilli() - props.loadTtlSec() * 1000L;
            for (Object v : m.values()) {
                String[] parts = v.toString().split("\\|");
                if (parts.length == 2 && Long.parseLong(parts[1]) >= min) {
                    sum += Double.parseDouble(parts[0]);
                    n++;
                }
            }
            return Optional.of(new Load(sum, n));
        } catch (Exception e) {
            errors.increment();
            return Optional.empty();
        }
    }
}
