package com.gridpulse.metering;

import com.gridpulse.metering.ProgressEmitter.State;
import com.gridpulse.platform.messaging.EventEnvelope;
import com.gridpulse.platform.messaging.NonRetryableEventException;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Applies charging.* lifecycle events to session_meter_state. Called inside the EventProcessor transaction.
 * A reading that arrived before charging.started is "parked" (stored without context); when the context appears, the state
 * is rebuilt from the stored readings so nothing is lost and the first progress event reflects the real latest values.
 */
@Service
public class SessionContextService {
    private static final Logger log = LoggerFactory.getLogger(SessionContextService.class);
    private final JdbcClient jdbc;
    private final ProgressEmitter progress;
    private final LoadCache loadCache;

    public SessionContextService(JdbcClient jdbc, ProgressEmitter progress, LoadCache loadCache) {
        this.jdbc = jdbc;
        this.progress = progress;
        this.loadCache = loadCache;
    }

    @Transactional
    public void apply(EventEnvelope env) {
        UUID sessionId = uuid(env, "sessionId");
        switch (env.eventType()) {
            case "charging.started" -> started(env, sessionId);
            case "charging.paused" -> setStatus(sessionId, "PAUSED");
            case "charging.resumed" -> setStatus(sessionId, "ACTIVE");
            case "charging.completed", "charging.failed", "charging.cancelled" -> finalizeSession(sessionId);
            default -> { /* not relevant */ }
        }
    }

    private void started(EventEnvelope env, UUID sessionId) {
        UUID charger = uuid(env, "chargerId");
        UUID feeder = uuid(env, "feederId");
        BigDecimal energy = env.payload().path("energyRequestedKwh").decimalValue();
        jdbc.sql("""
                INSERT INTO session_meter_state(session_id, charger_id, feeder_id, status, energy_requested_kwh, updated_at)
                VALUES (:s, :c, :f, 'ACTIVE', :e, now())
                ON CONFLICT (session_id) DO UPDATE SET charger_id = EXCLUDED.charger_id, feeder_id = EXCLUDED.feeder_id,
                    energy_requested_kwh = EXCLUDED.energy_requested_kwh,
                    status = CASE WHEN session_meter_state.status = 'FINALIZED' THEN 'FINALIZED' ELSE 'ACTIVE' END, updated_at = now()
                """).param("s", sessionId).param("c", charger).param("f", feeder).param("e", energy).update();
        // Rebuild from parked readings (arrived before the context did).
        var latest = jdbc.sql("""
                SELECT seq, power_kw, soc_percent, measured_at FROM meter_readings WHERE session_id = :s ORDER BY seq DESC, measured_at DESC LIMIT 1
                """).param("s", sessionId).query((rs, i) -> new Object[]{rs.getLong("seq"), rs.getBigDecimal("power_kw"), rs.getBigDecimal("soc_percent"), rs.getTimestamp("measured_at")}).optional();
        if (latest.isEmpty()) return;
        BigDecimal maxCum = jdbc.sql("SELECT max(cumulative_energy_kwh) FROM meter_readings WHERE session_id = :s").param("s", sessionId).query(BigDecimal.class).single();
        State s = jdbc.sql("""
                UPDATE session_meter_state SET delivered_energy_kwh = GREATEST(delivered_energy_kwh, :cum),
                    latest_power_kw = CASE WHEN :seq > last_seq THEN :p ELSE latest_power_kw END,
                    latest_soc = CASE WHEN :seq > last_seq THEN :soc ELSE latest_soc END,
                    last_measured_at = CASE WHEN :seq > last_seq THEN :at ELSE last_measured_at END,
                    last_seq = GREATEST(last_seq, :seq), updated_at = now()
                WHERE session_id = :s AND status <> 'FINALIZED'
                RETURNING session_id, charger_id, feeder_id, status, energy_requested_kwh, delivered_energy_kwh, latest_power_kw, latest_soc,
                          last_seq, last_measured_at, last_progress_emitted_at, target_notified, true AS due
                """).param("cum", maxCum).param("seq", latest.get()[0]).param("p", latest.get()[1]).param("soc", latest.get()[2])
                .param("at", (Timestamp) latest.get()[3]).param("s", sessionId).query(IngestService::mapState).optional().orElse(null);
        if (s != null && progress.emitIfDue(s, env, true)) {
            log.info("session {} started after {} parked reading(s); emitted initial progress", sessionId, latest.get()[0]);
        }
    }

    private void setStatus(UUID sessionId, String status) {
        int n = jdbc.sql("UPDATE session_meter_state SET status = :st, updated_at = now() WHERE session_id = :s AND status <> 'FINALIZED'")
                .param("st", status).param("s", sessionId).update();
        if (n == 0) log.debug("status {} for unknown or finalized session {} ignored", status, sessionId);
    }

    private void finalizeSession(UUID sessionId) {
        var feeder = jdbc.sql("UPDATE session_meter_state SET status = 'FINALIZED', updated_at = now() WHERE session_id = :s AND status <> 'FINALIZED' RETURNING feeder_id")
                .param("s", sessionId).query(UUID.class).optional();
        feeder.ifPresent(f -> loadCache.remove(f, sessionId));
    }

    private static UUID uuid(EventEnvelope env, String field) {
        try {
            return UUID.fromString(env.payload().path(field).asString());
        } catch (IllegalArgumentException e) {
            throw new NonRetryableEventException("payload." + field + " is not a UUID");
        }
    }
}
