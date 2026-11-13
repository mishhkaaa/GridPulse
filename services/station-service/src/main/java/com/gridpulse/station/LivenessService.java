package com.gridpulse.station;

import com.gridpulse.station.StationModel.OfflineReason;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Heartbeat liveness (ADR-0010). Redis ZSET {@code station:heartbeats}, score = last heartbeat epoch ms. Ephemeral and rebuildable:
 * <ul>
 *   <li>A station without an entry (new, service restarted onto empty Redis, Redis flushed) gets a fresh entry = a full grace window,
 *       so loss of Redis can never cause a false offline (fail-safe).</li>
 *   <li>If Redis is unreachable the detector skips the tick: detection is suspended, no state changes.</li>
 *   <li><b>Startup grace:</b> for one heartbeat timeout after THIS process started nothing is declared offline. While the service itself was
 *       down no heartbeat could be recorded, so every retained score is stale through no fault of the stations (found by the station-kill
 *       chaos experiment: without this, a Station Service restart flapped most stations OFFLINE).</li>
 * </ul>
 */
@Service
public class LivenessService {
    private static final Logger log = LoggerFactory.getLogger(LivenessService.class);
    static final String KEY = "station:heartbeats";

    private final StringRedisTemplate redis;
    private final StationService stations;
    private final StationProperties props;
    private final Counter heartbeats;
    private final Counter redisErrors;
    private final Counter timeouts;
    private final long startedAtMs = System.currentTimeMillis();

    public LivenessService(StringRedisTemplate redis, StationService stations, StationProperties props, MeterRegistry registry) {
        this.redis = redis;
        this.stations = stations;
        this.props = props;
        this.heartbeats = Counter.builder("gridpulse_heartbeats_total").register(registry);
        this.redisErrors = Counter.builder("gridpulse_redis_errors_total").tag("use", "heartbeats").register(registry);
        this.timeouts = Counter.builder("gridpulse_heartbeat_timeouts_total").register(registry);
    }

    long startedAtMs() { return startedAtMs; }

    /** Records a heartbeat. Redis failure is swallowed (soft dependency): the caller still gets 204. */
    public boolean touch(UUID stationId) {
        heartbeats.increment();
        try {
            redis.opsForZSet().add(KEY, stationId.toString(), Instant.now().toEpochMilli());
            return true;
        } catch (Exception e) {
            redisErrors.increment();
            log.warn("heartbeat for {} not recorded, Redis unavailable: {}", stationId, e.toString());
            return false;
        }
    }

    @Scheduled(fixedDelayString = "${gridpulse.station.detector-interval-ms:2000}")
    public void detect() {
        try {
            detectOnce(Instant.now().toEpochMilli());
        } catch (Exception e) {
            redisErrors.increment();
            log.warn("heartbeat detector tick skipped: {}", e.toString());
        }
    }

    /** One detector pass at the given clock reading (epoch ms); package-visible for deterministic tests. */
    int detectOnce(long nowMs) {
        if (nowMs - startedAtMs < props.heartbeatTimeoutSec() * 1000L) {
            return 0; // startup grace: stations must get one full timeout to reach this (new) process with a heartbeat
        }
        List<UUID> online = stations.onlineStationIds();
        for (UUID id : online) {
            redis.opsForZSet().addIfAbsent(KEY, id.toString(), nowMs); // unknown => start a grace window now
        }
        Set<String> stale = redis.opsForZSet().rangeByScore(KEY, 0, nowMs - props.heartbeatTimeoutSec() * 1000L);
        int changed = 0;
        if (stale != null) {
            for (String s : stale) {
                UUID id = UUID.fromString(s);
                if (!online.contains(id)) continue; // already offline (operator) or deleted; keep the entry for the next heartbeat
                stations.setOffline(id, OfflineReason.HEARTBEAT_TIMEOUT, null);
                timeouts.increment();
                changed++;
            }
        }
        return changed;
    }
}
