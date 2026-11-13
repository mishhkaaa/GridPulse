package com.gridpulse.incident;

import com.gridpulse.incident.IncidentModel.*;
import com.gridpulse.incident.IncidentRules.Action;
import com.gridpulse.platform.messaging.EventCodec;
import com.gridpulse.platform.messaging.EventEnvelope;
import com.gridpulse.platform.messaging.OutboxWriter;
import com.gridpulse.platform.web.ApiException;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Incident lifecycle. Deduplication is guaranteed by the database (unique unresolved incident per type+subject), so duplicate events,
 * concurrent consumers and repeated detector ticks can never create two incidents for the same fact. All transitions follow
 * {@link IncidentStatus}; every change writes an incident_history row and, for open/resolve, an outbox event in the same transaction.
 */
@Service
public class IncidentService {
    private static final Logger log = LoggerFactory.getLogger(IncidentService.class);
    public static final String TOPIC = "gridpulse.incident.events.v1";
    static final String PRODUCER = "Incident & Recovery Service";
    static final String SYSTEMIC_SUBJECT = "gridpulse.metering.progress.v1";

    private final JdbcClient jdbc;
    private final OutboxWriter outbox;
    private final EventCodec codec;
    private final IncidentProperties props;
    private final MeterRegistry registry;

    public IncidentService(JdbcClient jdbc, OutboxWriter outbox, EventCodec codec, IncidentProperties props, MeterRegistry registry) {
        this.jdbc = jdbc;
        this.outbox = outbox;
        this.codec = codec;
        this.props = props;
        this.registry = registry;
        for (IncidentType t : IncidentType.values()) {
            Gauge.builder("gridpulse_incidents_open", this, s -> s.countOpen(t)).tag("type", t.name()).register(registry);
        }
    }

    // ------------------------------------------------------------------ event-driven

    /** Executes the rule actions for one event. Runs inside the EventProcessor transaction (dedupe + effects atomic). */
    @Transactional
    public void apply(EventEnvelope cause) {
        if (isStale(cause)) {
            registry.counter("gridpulse_events_ignored_total", "reason", "stale").increment();
            log.info("ignoring stale {} (occurredAt {} is older than the newest applied event for the same subject)", cause.eventType(), cause.occurredAt());
            return;
        }
        for (Action a : IncidentRules.forEvent(cause)) {
            switch (a.kind()) {
                case OPEN -> open(a.type(), a.subjectType(), a.subjectId(), a.severity(), a.summary(), a.number() == null ? "{}" : "{\"previousCapacityKw\":" + a.number() + "}", cause.eventId(), cause.occurredAt());
                case RESOLVE -> resolve(a.type(), a.subjectId(), a.resolution(), cause.eventId(), cause.occurredAt());
                case MITIGATE -> mitigate(a.type(), a.subjectId(), a.summary());
                case RESOLVE_IF_CAPACITY_RESTORED -> resolveIfCapacityRestored(a.subjectId(), a.number(), cause.eventId(), cause.occurredAt());
                case LIVENESS_START -> jdbc.sql("""
                        INSERT INTO session_liveness(session_id, charger_id, monitored, last_progress_at, updated_at)
                        VALUES (:s, :c, true, now(), now())
                        ON CONFLICT (session_id) DO UPDATE SET charger_id = EXCLUDED.charger_id, monitored = true, last_progress_at = now(), updated_at = now()
                        """).param("s", UUID.fromString(a.subjectId())).param("c", UUID.fromString(a.text())).update();
                case LIVENESS_PAUSE -> jdbc.sql("UPDATE session_liveness SET monitored = false, updated_at = now() WHERE session_id = :s").param("s", UUID.fromString(a.subjectId())).update();
                case LIVENESS_RESUME -> jdbc.sql("UPDATE session_liveness SET monitored = true, last_progress_at = now(), updated_at = now() WHERE session_id = :s").param("s", UUID.fromString(a.subjectId())).update();
                case LIVENESS_STOP -> jdbc.sql("DELETE FROM session_liveness WHERE session_id = :s").param("s", UUID.fromString(a.subjectId())).update();
                case LIVENESS_TOUCH -> {
                    int n = jdbc.sql("UPDATE session_liveness SET last_progress_at = now(), updated_at = now() WHERE session_id = :s").param("s", UUID.fromString(a.subjectId())).update();
                    if (n > 0 && a.text() != null) {
                        // The device is talking again: the per-charger silence incident is over.
                        resolve(IncidentType.TELEMETRY_SILENT, a.text(), Resolution.AUTO_RECOVERED, cause.eventId(), cause.occurredAt());
                    }
                }
            }
        }
    }

    /**
     * Event-time ordering guard for station/charger state events (see V2__subject_state.sql). True if a NEWER event for the same subject was
     * already applied. Equal timestamps are applied (idempotent redelivery is handled separately by processed_events).
     */
    boolean isStale(EventEnvelope e) {
        String key = switch (e.eventType()) {
            case "station.offline", "station.online" -> "STATION:" + e.payload().path("stationId").asString();
            case "charger.faulted", "charger.recovered" -> "CHARGER:" + e.payload().path("chargerId").asString();
            default -> null;
        };
        if (key == null) return false;
        boolean applied = jdbc.sql("""
                INSERT INTO subject_state(subject_key, last_event_at) VALUES (:k, :t)
                ON CONFLICT (subject_key) DO UPDATE SET last_event_at = EXCLUDED.last_event_at WHERE subject_state.last_event_at <= EXCLUDED.last_event_at
                RETURNING 1
                """).param("k", key).param("t", Timestamp.from(e.occurredAt())).query(Integer.class).optional().isPresent();
        return !applied;
    }

    // ------------------------------------------------------------------ transitions

    /** Opens an incident unless an unresolved one exists for (type, subject). Returns the id of the new incident, empty if it was a duplicate. */
    @Transactional
    public Optional<UUID> open(IncidentType type, SubjectType subjectType, String subjectId, Severity severity, String summary, String contextJson, UUID causationId) {
        return open(type, subjectType, subjectId, severity, summary, contextJson, causationId, now());
    }

    /**
     * @param at when the incident BEGAN (the triggering event's occurredAt). After a service restart that replays retained events this is
     *           what keeps openedAt and the measured recovery time truthful instead of reflecting the replay moment.
     */
    @Transactional
    public Optional<UUID> open(IncidentType type, SubjectType subjectType, String subjectId, Severity severity, String summary, String contextJson, UUID causationId, Instant at) {
        UUID id = UUID.randomUUID();
        Instant now = at.truncatedTo(ChronoUnit.MILLIS);
        Optional<UUID> created = jdbc.sql("""
                INSERT INTO incidents(incident_id, type, severity, status, subject_type, subject_id, summary, context, opened_at)
                VALUES (:id, :type, :sev, 'OPEN', :st, :sid, :summary, CAST(:ctx AS jsonb), :now)
                ON CONFLICT (type, subject_id) WHERE status <> 'RESOLVED' DO NOTHING RETURNING incident_id
                """).param("id", id).param("type", type.name()).param("sev", severity.name()).param("st", subjectType.name()).param("sid", subjectId)
                .param("summary", summary).param("ctx", contextJson == null ? "{}" : contextJson).param("now", Timestamp.from(now)).query(UUID.class).optional();
        if (created.isEmpty()) {
            registry.counter("gridpulse_incidents_deduplicated_total", "type", type.name()).increment();
            return Optional.empty();
        }
        history(id, null, IncidentStatus.OPEN, summary);
        outbox.write(TOPIC, id.toString(), codec.create("incident.created", PRODUCER, "Incident", id, causationId,
                new IncidentCreatedPayload(id, type, severity, subjectType, subjectId, now, summary)));
        registry.counter("gridpulse_incidents_total", "type", type.name()).increment();
        log.info("incident {} opened: {} {} ({})", id, type, subjectId, severity);
        return created;
    }

    @Transactional
    public boolean mitigate(IncidentType type, String subjectId, String note) {
        Optional<UUID> id = jdbc.sql("UPDATE incidents SET status = 'MITIGATING', mitigating_at = now(), version = version + 1 WHERE type = :t AND subject_id = :s AND status = 'OPEN' RETURNING incident_id")
                .param("t", type.name()).param("s", subjectId).query(UUID.class).optional();
        id.ifPresent(i -> history(i, IncidentStatus.OPEN, IncidentStatus.MITIGATING, note == null ? "recovery action in progress" : note));
        return id.isPresent();
    }

    /** Resolves the unresolved incident of (type, subject), if any. Idempotent: resolving twice is a no-op. */
    @Transactional
    public Optional<UUID> resolve(IncidentType type, String subjectId, Resolution resolution, UUID causationId) {
        return resolve(type, subjectId, resolution, causationId, now());
    }

    @Transactional
    public Optional<UUID> resolve(IncidentType type, String subjectId, Resolution resolution, UUID causationId, Instant at) {
        Optional<UUID> id = jdbc.sql("SELECT incident_id FROM incidents WHERE type = :t AND subject_id = :s AND status <> 'RESOLVED' FOR UPDATE")
                .param("t", type.name()).param("s", subjectId).query(UUID.class).optional();
        id.ifPresent(i -> finish(i, resolution, causationId, at));
        return id;
    }

    @Transactional
    public Incident resolveById(UUID id, Resolution resolution) {
        var status = jdbc.sql("SELECT status FROM incidents WHERE incident_id = :i FOR UPDATE").param("i", id).query(String.class).optional()
                .orElseThrow(() -> ApiException.notFound("incident", id));
        if (!"RESOLVED".equals(status)) finish(id, resolution, null, now());
        return get(id);
    }

    private void finish(UUID id, Resolution resolution, UUID causationId, Instant at) {
        Instant now = at.truncatedTo(ChronoUnit.MILLIS);
        var row = jdbc.sql("""
                UPDATE incidents SET status = 'RESOLVED', resolved_at = :now, resolution = :r, version = version + 1,
                       time_to_recover_sec = GREATEST(0, round(EXTRACT(EPOCH FROM (:now - opened_at))::numeric, 3))
                WHERE incident_id = :id AND status <> 'RESOLVED'
                RETURNING type, subject_type, subject_id, status, time_to_recover_sec
                """).param("now", Timestamp.from(now)).param("r", resolution.name()).param("id", id)
                .query((rs, i) -> new Object[]{IncidentType.valueOf(rs.getString("type")), SubjectType.valueOf(rs.getString("subject_type")), rs.getString("subject_id"), rs.getBigDecimal("time_to_recover_sec")}).optional();
        if (row.isEmpty()) return;
        history(id, null, IncidentStatus.RESOLVED, "resolved: " + resolution);
        IncidentType type = (IncidentType) row.get()[0];
        BigDecimal ttr = (BigDecimal) row.get()[3];
        outbox.write(TOPIC, id.toString(), codec.create("incident.resolved", PRODUCER, "Incident", id, causationId,
                new IncidentResolvedPayload(id, type, (SubjectType) row.get()[1], (String) row.get()[2], now, resolution, ttr.max(BigDecimal.ZERO).setScale(3, RoundingMode.HALF_UP))));
        DistributionSummary.builder("gridpulse_incident_recovery_seconds").tag("type", type.name()).publishPercentileHistogram().register(registry).record(ttr.doubleValue());
        log.info("incident {} resolved ({}) after {} s", id, resolution, ttr);
    }

    @Transactional
    public void resolveIfCapacityRestored(String feederId, double newCapacityKw, UUID causationId, Instant at) {
        var open = jdbc.sql("SELECT incident_id, (context->>'previousCapacityKw')::numeric AS prev FROM incidents WHERE type = 'CAPACITY_REDUCTION' AND subject_id = :s AND status <> 'RESOLVED' FOR UPDATE")
                .param("s", feederId).query((rs, i) -> new Object[]{rs.getObject("incident_id", UUID.class), rs.getBigDecimal("prev")}).optional();
        if (open.isPresent() && (open.get()[1] == null || newCapacityKw >= ((BigDecimal) open.get()[1]).doubleValue())) {
            finish((UUID) open.get()[0], Resolution.AUTO_RECOVERED, causationId, at);
        }
    }

    // ------------------------------------------------------------------ detectors (scheduled)

    /**
     * Telemetry-gap detection. If most monitored sessions fall silent together, the problem is the pipeline (e.g. Metering down), not the
     * chargers: raise ONE systemic incident on the topic - Station Service ignores it - instead of faulting every charger.
     */
    @Transactional
    public void detectTelemetrySilence() {
        int silentAfter = props.telemetrySilentAfterSec();
        long monitored = jdbc.sql("SELECT count(*) FROM session_liveness WHERE monitored").query(Long.class).single();
        List<UUID> silentChargers = jdbc.sql("SELECT DISTINCT charger_id FROM session_liveness WHERE monitored AND last_progress_at < now() - make_interval(secs => :s)")
                .param("s", silentAfter).query(UUID.class).list();
        long silentSessions = jdbc.sql("SELECT count(*) FROM session_liveness WHERE monitored AND last_progress_at < now() - make_interval(secs => :s)")
                .param("s", silentAfter).query(Long.class).single();
        boolean systemic = monitored >= props.systemicSilenceMinSessions() && silentSessions >= props.systemicSilenceRatio() * monitored;
        if (systemic) {
            open(IncidentType.TELEMETRY_SILENT, SubjectType.TOPIC, SYSTEMIC_SUBJECT, Severity.HIGH,
                    "Systemic telemetry silence: " + silentSessions + " of " + monitored + " charging sessions silent for > " + silentAfter + " s (pipeline problem, chargers not faulted)", "{}", null);
        } else {
            resolve(IncidentType.TELEMETRY_SILENT, SYSTEMIC_SUBJECT, Resolution.AUTO_RECOVERED, null);
            for (UUID charger : silentChargers) {
                open(IncidentType.TELEMETRY_SILENT, SubjectType.CHARGER, charger.toString(), Severity.MEDIUM,
                        "No meter progress from charger " + charger + " for > " + silentAfter + " s while a session is charging", "{}", null);
            }
        }
        // Probe/retry: a charger faulted because of silence is released again after the cooldown (Station recovers it on incident.resolved).
        List<String> cooled = jdbc.sql("SELECT subject_id FROM incidents WHERE type = 'TELEMETRY_SILENT' AND status = 'MITIGATING' AND subject_type = 'CHARGER' AND mitigating_at < now() - make_interval(secs => :c)")
                .param("c", props.telemetryCooldownSec()).query(String.class).list();
        for (String c : cooled) resolve(IncidentType.TELEMETRY_SILENT, c, Resolution.AUTO_RECOVERED, null);
    }

    /** Raises severity one level (once) for incidents that stayed unresolved longer than the escalation threshold. */
    @Transactional
    public int escalateOverdue() {
        var rows = jdbc.sql("SELECT incident_id, severity FROM incidents WHERE status <> 'RESOLVED' AND NOT escalated AND opened_at < now() - make_interval(secs => :s) FOR UPDATE")
                .param("s", props.escalationAfterSec()).query((rs, i) -> new Object[]{rs.getObject("incident_id", UUID.class), Severity.valueOf(rs.getString("severity"))}).list();
        for (Object[] r : rows) {
            Severity next = ((Severity) r[1]).escalated();
            jdbc.sql("UPDATE incidents SET severity = :s, escalated = true, version = version + 1 WHERE incident_id = :i").param("s", next.name()).param("i", r[0]).update();
            history((UUID) r[0], null, null, "escalated " + r[1] + " -> " + next + " (unresolved > " + props.escalationAfterSec() + " s)");
            registry.counter("gridpulse_incidents_escalated_total").increment();
        }
        return rows.size();
    }

    // ------------------------------------------------------------------ queries

    @Transactional(readOnly = true)
    public Incident get(UUID id) {
        return jdbc.sql("SELECT * FROM incidents WHERE incident_id = :i").param("i", id).query(IncidentService::map).optional().orElseThrow(() -> ApiException.notFound("incident", id));
    }

    @Transactional(readOnly = true)
    public IncidentPage list(int page, int size, IncidentStatus status, IncidentType type, String subjectId) {
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        if (status != null) where.append(" AND status = :status");
        if (type != null) where.append(" AND type = :type");
        if (subjectId != null) where.append(" AND subject_id = :sid");
        var count = jdbc.sql("SELECT count(*) FROM incidents" + where);
        var q = jdbc.sql("SELECT * FROM incidents" + where + " ORDER BY opened_at DESC, incident_id LIMIT :size OFFSET :off");
        if (status != null) { count = count.param("status", status.name()); q = q.param("status", status.name()); }
        if (type != null) { count = count.param("type", type.name()); q = q.param("type", type.name()); }
        if (subjectId != null) { count = count.param("sid", subjectId); q = q.param("sid", subjectId); }
        long total = count.query(Long.class).single();
        return new IncidentPage(q.param("size", size).param("off", (long) page * size).query(IncidentService::map).list(), page, size, total, (int) Math.ceil(total / (double) size));
    }

    @Transactional(readOnly = true)
    public List<String> history(UUID id) {
        return jdbc.sql("SELECT to_status || ': ' || note FROM incident_history WHERE incident_id = :i ORDER BY id").param("i", id).query(String.class).list();
    }

    // ------------------------------------------------------------------ helpers

    private void history(UUID id, IncidentStatus from, IncidentStatus to, String note) {
        jdbc.sql("INSERT INTO incident_history(incident_id, at, from_status, to_status, note) VALUES (:i, now(), :f, :t, :n)")
                .param("i", id).param("f", from == null ? null : from.name()).param("t", to == null ? "ESCALATED" : to.name()).param("n", note).update();
    }

    private double countOpen(IncidentType t) {
        try { return jdbc.sql("SELECT count(*) FROM incidents WHERE type = :t AND status <> 'RESOLVED'").param("t", t.name()).query(Long.class).single(); }
        catch (Exception e) { return Double.NaN; }
    }

    private static Instant now() { return Instant.now().truncatedTo(ChronoUnit.MILLIS); }

    static Incident map(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        Timestamp res = rs.getTimestamp("resolved_at");
        String resolution = rs.getString("resolution");
        return new Incident(rs.getObject("incident_id", UUID.class), IncidentType.valueOf(rs.getString("type")), Severity.valueOf(rs.getString("severity")),
                IncidentStatus.valueOf(rs.getString("status")), SubjectType.valueOf(rs.getString("subject_type")), rs.getString("subject_id"), rs.getString("summary"),
                rs.getTimestamp("opened_at").toInstant(), res == null ? null : res.toInstant(), resolution == null ? null : Resolution.valueOf(resolution), rs.getBigDecimal("time_to_recover_sec"));
    }
}
