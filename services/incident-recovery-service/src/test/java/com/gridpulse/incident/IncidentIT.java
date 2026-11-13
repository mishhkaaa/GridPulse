package com.gridpulse.incident;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.gridpulse.incident.OwnerApi.OwnerUnavailableException;
import com.gridpulse.testsupport.EventFixtures;
import com.gridpulse.testsupport.KafkaTestClient;
import com.gridpulse.testsupport.SchemaAssertions;
import com.gridpulse.testsupport.SharedInfra;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(properties = {
        "gridpulse.incident.detector-interval-ms=3600000", "gridpulse.incident.dlq-monitor-interval-ms=3600000",
        "gridpulse.incident.reconciliation.enabled=false", "gridpulse.incident.telemetry-silent-after-sec=30", "gridpulse.incident.telemetry-cooldown-sec=30"})
@AutoConfigureMockMvc
class IncidentIT {
    static final SharedInfra.Db DB = SharedInfra.newDatabase();
    static final String STATION_T = "gridpulse.station.events.v1", GRID_T = "gridpulse.grid.events.v1", SESSION_T = "gridpulse.session.events.v1",
            PROGRESS_T = "gridpulse.metering.progress.v1", INCIDENT_T = IncidentService.TOPIC;

    static {
        try (KafkaTestClient k = KafkaTestClient.forSharedKafka()) {
            k.createTopics(3, STATION_T, GRID_T, SESSION_T, PROGRESS_T, INCIDENT_T);
            k.createTopics(1, DlqService.DLQ_TOPICS.toArray(String[]::new));
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        SharedInfra.springProperties(DB, false).forEach((k, v) -> r.add(k, () -> v));
    }

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired ObjectMapper mapper;
    @Autowired IncidentService incidents;
    @Autowired DlqService dlq;
    @MockitoBean OwnerApi owners;

    @BeforeEach
    void clean() {
        // DELETE (row locks), not TRUNCATE (exclusive table lock): the service may still be finishing a transaction from the previous test.
        for (String t : new String[]{"incident_history", "incidents", "session_liveness", "reconciliation_findings", "reconciliation_observations", "reconciliation_runs"}) {
            jdbc.sql("DELETE FROM " + t).update();
        }
    }

    // ---------------------------------------------------------------- helpers
    void send(String topic, String key, JsonNode ev) {
        try (KafkaTestClient k = KafkaTestClient.forSharedKafka()) { k.send(topic, key, ev.toString()); }
    }

    JsonNode incident(String type, String subject) {
        var rows = jdbc.sql("SELECT incident_id, status, severity, resolution, time_to_recover_sec, escalated FROM incidents WHERE type = :t AND subject_id = :s ORDER BY opened_at DESC")
                .param("t", type).param("s", subject).query((rs, i) -> mapper.createObjectNode().put("id", rs.getString(1)).put("status", rs.getString(2))
                        .put("severity", rs.getString(3)).put("resolution", rs.getString(4)).put("ttr", rs.getBigDecimal(5) == null ? -1 : rs.getBigDecimal(5).doubleValue()).put("escalated", rs.getBoolean(6))).list();
        return rows.isEmpty() ? null : rows.getFirst();
    }

    long incidentCount(String type, String subject) {
        return jdbc.sql("SELECT count(*) FROM incidents WHERE type = :t AND subject_id = :s").param("t", type).param("s", subject).query(Long.class).single();
    }

    void awaitIncident(String type, String subject, String status) {
        await().atMost(Duration.ofSeconds(40)).until(() -> { JsonNode i = incident(type, subject); return i != null && status.equals(i.get("status").asString()); });
    }

    List<JsonNode> publishedIncidentEvents(String eventType, String subject, int atLeast) {
        try (KafkaTestClient k = KafkaTestClient.forSharedKafka()) {
            var recs = k.readUntil(INCIDENT_T, l -> l.stream().filter(r -> matches(r.value(), eventType, subject)).count() >= atLeast, Duration.ofSeconds(30));
            return recs.stream().filter(r -> matches(r.value(), eventType, subject)).map(r -> { SchemaAssertions.assertValid(r.value()); return mapper.readTree(r.value()); }).toList();
        }
    }

    boolean matches(String json, String eventType, String subject) {
        JsonNode n = mapper.readTree(json);
        return eventType.equals(n.get("eventType").asString()) && subject.equals(n.get("payload").path("subjectId").asString());
    }

    JsonNode runReconciliation(boolean dry) throws Exception {
        String body = mvc.perform(post("/api/v1/reconciliation/runs").contentType(MediaType.APPLICATION_JSON).content("{\"dryRun\":" + dry + "}"))
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
        String id = mapper.readTree(body).get("runId").asString();
        AtomicReference<JsonNode> out = new AtomicReference<>();
        await().atMost(Duration.ofSeconds(30)).until(() -> {
            JsonNode r = mapper.readTree(mvc.perform(get("/api/v1/reconciliation/runs/" + id)).andReturn().getResponse().getContentAsString());
            out.set(r);
            return !"RUNNING".equals(r.get("status").asString());
        });
        assertThat(out.get().get("status").asString()).isEqualTo("COMPLETED");
        return out.get();
    }

    static List<String> outcomes(JsonNode run, String checkPrefix) {
        List<String> o = new java.util.ArrayList<>();
        run.get("findings").forEach(f -> { if (f.get("check").asString().startsWith(checkPrefix)) o.add(f.get("outcome").asString()); });
        return o;
    }

    // ---------------------------------------------------------------- event-driven incidents
    @Test
    void stationOutageIsOpenedOnceResolvedOnRecoveryAndRecurrenceIsANewIncident() {
        String station = UUID.randomUUID().toString();
        var off = EventFixtures.example("station.offline", "stationId", "stationId", station, "reason", "HEARTBEAT_TIMEOUT");
        send(STATION_T, station, off);
        send(STATION_T, station, off);                                                                    // exact redelivery
        send(STATION_T, station, EventFixtures.example("station.offline", "stationId", "stationId", station)); // different event, same fact
        awaitIncident("STATION_OUTAGE", station, "OPEN");
        await().during(Duration.ofSeconds(2)).atMost(Duration.ofSeconds(10)).until(() -> incidentCount("STATION_OUTAGE", station) == 1);
        JsonNode created = publishedIncidentEvents("incident.created", station, 1).getFirst();
        assertThat(created.get("payload").get("type").asString()).isEqualTo("STATION_OUTAGE");
        assertThat(created.get("payload").get("severity").asString()).isEqualTo("HIGH");
        assertThat(created.get("payload").get("subjectType").asString()).isEqualTo("STATION");
        assertThat(created.get("causationId").isNull()).as("causation is the triggering event").isFalse();
        assertThat(publishedIncidentEvents("incident.created", station, 1)).hasSize(1);

        send(STATION_T, station, EventFixtures.example("station.online", "stationId", "stationId", station));
        awaitIncident("STATION_OUTAGE", station, "RESOLVED");
        JsonNode i = incident("STATION_OUTAGE", station);
        assertThat(i.get("resolution").asString()).isEqualTo("AUTO_RECOVERED");
        assertThat(i.get("ttr").asDouble()).as("recovery time measured").isGreaterThanOrEqualTo(0);
        JsonNode resolved = publishedIncidentEvents("incident.resolved", station, 1).getFirst();
        assertThat(resolved.get("payload").get("timeToRecoverSec").asDouble()).isGreaterThanOrEqualTo(0);

        send(STATION_T, station, EventFixtures.example("station.offline", "stationId", "stationId", station));
        await().atMost(Duration.ofSeconds(40)).until(() -> incidentCount("STATION_OUTAGE", station) == 2);
        assertThat(jdbc.sql("SELECT count(*) FROM incidents WHERE type='STATION_OUTAGE' AND subject_id=:s AND status<>'RESOLVED'").param("s", station).query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void staleReplayedEventsNeverReopenOrRewriteNewerState() throws Exception {
        String station = UUID.randomUUID().toString();
        String t = java.time.Instant.now().toString();
        var recent = java.time.Instant.now();
        // newest fact first: the station is ONLINE at T+10 s (nothing to resolve yet)
        send(STATION_T, station, EventFixtures.example("station.online", "stationId", "stationId", station).put("occurredAt", recent.plusSeconds(10).toString()));
        // an OLD outage event (T) is replayed afterwards, e.g. from a DLQ or after an offset reset: it must not open an incident
        send(STATION_T, station, EventFixtures.example("station.offline", "stationId", "stationId", station).put("occurredAt", recent.toString()));
        Thread.sleep(3000);
        assertThat(incident("STATION_OUTAGE", station)).as("stale offline ignored").isNull();
        // a genuinely newer outage (T+20 s) is applied
        send(STATION_T, station, EventFixtures.example("station.offline", "stationId", "stationId", station).put("occurredAt", recent.plusSeconds(20).toString()));
        awaitIncident("STATION_OUTAGE", station, "OPEN");
        // and an old 'online' replayed later must not resolve it
        send(STATION_T, station, EventFixtures.example("station.online", "stationId", "stationId", station).put("occurredAt", recent.plusSeconds(15).toString()));
        Thread.sleep(3000);
        assertThat(incident("STATION_OUTAGE", station).get("status").asString()).isEqualTo("OPEN");
        String prom = mvc.perform(get("/actuator/prometheus")).andReturn().getResponse().getContentAsString();
        assertThat(prom).contains("gridpulse_events_ignored_total{reason=\"stale\"");
    }

    @Test
    void recoveryTimeIsMeasuredFromEventTimeNotFromWhenTheServiceHappenedToProcessTheEvents() {
        // Simulates a restart that replays retained events long after the outage: the measured recovery time must be the real one (60 s).
        String station = UUID.randomUUID().toString();
        var t0 = java.time.Instant.now().minusSeconds(300);
        send(STATION_T, station, EventFixtures.example("station.offline", "stationId", "stationId", station).put("occurredAt", t0.toString()));
        send(STATION_T, station, EventFixtures.example("station.online", "stationId", "stationId", station).put("occurredAt", t0.plusSeconds(60).toString()));
        awaitIncident("STATION_OUTAGE", station, "RESOLVED");
        JsonNode i = incident("STATION_OUTAGE", station);
        assertThat(i.get("ttr").asDouble()).isBetween(59.0, 61.0);
        var opened = jdbc.sql("SELECT opened_at FROM incidents WHERE subject_id = :s").param("s", station).query(java.sql.Timestamp.class).single().toInstant();
        assertThat(opened).isBetween(t0.minusSeconds(1), t0.plusSeconds(1));
    }

    @Test
    void resolvingAnUnknownOrAlreadyResolvedIncidentIsHarmless() {
        String station = UUID.randomUUID().toString();
        send(STATION_T, station, EventFixtures.example("station.online", "stationId", "stationId", station)); // online without prior outage
        send(STATION_T, station, EventFixtures.example("station.offline", "stationId", "stationId", station));
        awaitIncident("STATION_OUTAGE", station, "OPEN");
        send(STATION_T, station, EventFixtures.example("station.online", "stationId", "stationId", station));
        send(STATION_T, station, EventFixtures.example("station.online", "stationId", "stationId", station));
        awaitIncident("STATION_OUTAGE", station, "RESOLVED");
        assertThat(incidentCount("STATION_OUTAGE", station)).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM outbox_events WHERE event_type = 'incident.resolved' AND payload->'payload'->>'subjectId' = :s").param("s", station).query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void chargerFaultAndRecovery() {
        String charger = UUID.randomUUID().toString();
        send(STATION_T, "st", EventFixtures.example("charger.faulted", "stationId", "chargerId", charger, "reason", "HARDWARE_FAULT"));
        awaitIncident("CHARGER_FAULT", charger, "OPEN");
        assertThat(incident("CHARGER_FAULT", charger).get("severity").asString()).isEqualTo("MEDIUM");
        send(STATION_T, "st", EventFixtures.example("charger.recovered", "stationId", "chargerId", charger));
        awaitIncident("CHARGER_FAULT", charger, "RESOLVED");
    }

    @Test
    void capacityReductionOpensAndOnlyAFullRestoreResolvesIt() {
        String feeder = UUID.randomUUID().toString();
        send(GRID_T, feeder, EventFixtures.example("grid.capacity.changed", "feederId", "feederId", feeder, "previousCapacityKw", 500.0, "newCapacityKw", 200.0, "curtailmentApplied", true));
        awaitIncident("CAPACITY_REDUCTION", feeder, "OPEN");
        assertThat(incident("CAPACITY_REDUCTION", feeder).get("severity").asString()).isEqualTo("CRITICAL");
        send(GRID_T, feeder, EventFixtures.example("grid.capacity.changed", "feederId", "feederId", feeder, "previousCapacityKw", 200.0, "newCapacityKw", 350.0, "curtailmentApplied", false));
        send(GRID_T, feeder, EventFixtures.example("grid.capacity.changed", "feederId", "feederId", feeder, "previousCapacityKw", 350.0, "newCapacityKw", 500.0, "curtailmentApplied", false));
        awaitIncident("CAPACITY_REDUCTION", feeder, "RESOLVED");
        assertThat(incident("CAPACITY_REDUCTION", feeder).get("resolution").asString()).isEqualTo("AUTO_RECOVERED");
    }

    @Test
    void partialRestoreDoesNotResolveTheCapacityIncident() throws Exception {
        String feeder = UUID.randomUUID().toString();
        send(GRID_T, feeder, EventFixtures.example("grid.capacity.changed", "feederId", "feederId", feeder, "previousCapacityKw", 500.0, "newCapacityKw", 200.0, "curtailmentApplied", false));
        awaitIncident("CAPACITY_REDUCTION", feeder, "OPEN");
        send(GRID_T, feeder, EventFixtures.example("grid.capacity.changed", "feederId", "feederId", feeder, "previousCapacityKw", 200.0, "newCapacityKw", 300.0, "curtailmentApplied", false));
        Thread.sleep(2500);
        assertThat(incident("CAPACITY_REDUCTION", feeder).get("status").asString()).isEqualTo("OPEN");
    }

    @Test
    void internalSessionFailuresBecomeIncidentsUserFacingOnesDoNot() throws Exception {
        String bad = UUID.randomUUID().toString(), benign = UUID.randomUUID().toString();
        send(SESSION_T, bad, EventFixtures.example("charging.failed", "sessionId", "sessionId", bad, "reason", "INTERNAL"));
        send(SESSION_T, benign, EventFixtures.example("charging.failed", "sessionId", "sessionId", benign, "reason", "DEADLINE_PASSED"));
        awaitIncident("SESSION_STUCK", bad, "OPEN");
        Thread.sleep(1500);
        assertThat(incidentCount("SESSION_STUCK", benign)).isZero();
    }

    // ---------------------------------------------------------------- telemetry silence
    void startSession(String session, String charger) {
        send(SESSION_T, session, EventFixtures.example("charging.started", "sessionId", "sessionId", session, "chargerId", charger));
        await().atMost(Duration.ofSeconds(40)).until(() -> jdbc.sql("SELECT count(*) FROM session_liveness WHERE session_id = :s").param("s", UUID.fromString(session)).query(Long.class).single() == 1);
    }

    void makeSilent(String session) {
        jdbc.sql("UPDATE session_liveness SET last_progress_at = now() - interval '5 minutes' WHERE session_id = :s").param("s", UUID.fromString(session)).update();
    }

    @Test
    void silentChargerLifecycleOpensMitigatesAndAfterCooldownIsReleasedForRetry() {
        String session = UUID.randomUUID().toString(), charger = UUID.randomUUID().toString();
        startSession(session, charger);
        incidents.detectTelemetrySilence();
        assertThat(incident("TELEMETRY_SILENT", charger)).as("not silent yet").isNull();
        makeSilent(session);
        incidents.detectTelemetrySilence();
        incidents.detectTelemetrySilence(); // idempotent: still one incident
        assertThat(incidentCount("TELEMETRY_SILENT", charger)).isEqualTo(1);
        JsonNode created = publishedIncidentEvents("incident.created", charger, 1).getFirst();
        assertThat(created.get("payload").get("subjectType").asString()).isEqualTo("CHARGER");   // Station Service reacts to exactly this shape

        send(STATION_T, "st", EventFixtures.example("charger.faulted", "stationId", "chargerId", charger, "reason", "TELEMETRY_SILENT"));
        awaitIncident("TELEMETRY_SILENT", charger, "MITIGATING");
        assertThat(incidentCount("CHARGER_FAULT", charger)).as("no duplicate incident for the same fact").isZero();

        incidents.detectTelemetrySilence();
        assertThat(incident("TELEMETRY_SILENT", charger).get("status").asString()).as("cooldown not elapsed").isEqualTo("MITIGATING");
        jdbc.sql("UPDATE incidents SET mitigating_at = now() - interval '5 minutes' WHERE type = 'TELEMETRY_SILENT' AND subject_id = :s").param("s", charger).update();
        incidents.detectTelemetrySilence();
        assertThat(incident("TELEMETRY_SILENT", charger).get("status").asString()).isEqualTo("RESOLVED");
        assertThat(publishedIncidentEvents("incident.resolved", charger, 1)).hasSize(1); // Station recovers the charger on this event
    }

    @Test
    void progressResumingResolvesTheSilenceIncident() {
        String session = UUID.randomUUID().toString(), charger = UUID.randomUUID().toString();
        startSession(session, charger);
        makeSilent(session);
        incidents.detectTelemetrySilence();
        assertThat(incident("TELEMETRY_SILENT", charger).get("status").asString()).isEqualTo("OPEN");
        send(PROGRESS_T, session, EventFixtures.example("meter.progress.updated", "sessionId", "sessionId", session, "chargerId", charger));
        awaitIncident("TELEMETRY_SILENT", charger, "RESOLVED");
    }

    @Test
    void pausedSessionsAreNotMonitoredAndResumeRestartsTheClock() {
        String session = UUID.randomUUID().toString(), charger = UUID.randomUUID().toString();
        startSession(session, charger);
        send(SESSION_T, session, EventFixtures.example("charging.paused", "sessionId", "sessionId", session));
        await().atMost(Duration.ofSeconds(40)).until(() -> !jdbc.sql("SELECT monitored FROM session_liveness WHERE session_id = :s").param("s", UUID.fromString(session)).query(Boolean.class).single());
        makeSilent(session);
        incidents.detectTelemetrySilence();
        assertThat(incident("TELEMETRY_SILENT", charger)).isNull();
        send(SESSION_T, session, EventFixtures.example("charging.resumed", "sessionId", "sessionId", session));
        await().atMost(Duration.ofSeconds(40)).until(() -> jdbc.sql("SELECT monitored FROM session_liveness WHERE session_id = :s").param("s", UUID.fromString(session)).query(Boolean.class).single());
        incidents.detectTelemetrySilence();
        assertThat(incident("TELEMETRY_SILENT", charger)).as("clock restarted on resume").isNull();
    }

    @Test
    void systemicSilenceRaisesOneTopicIncidentInsteadOfFaultingEveryCharger() {
        List<String> chargers = new java.util.ArrayList<>();
        for (int i = 0; i < 4; i++) {
            String s = UUID.randomUUID().toString(), c = UUID.randomUUID().toString();
            chargers.add(c);
            startSession(s, c);
            makeSilent(s);
        }
        incidents.detectTelemetrySilence();
        assertThat(incidentCount("TELEMETRY_SILENT", IncidentService.SYSTEMIC_SUBJECT)).isEqualTo(1);
        for (String c : chargers) assertThat(incident("TELEMETRY_SILENT", c)).as("no per-charger incident for a pipeline problem").isNull();
        assertThat(publishedIncidentEvents("incident.created", IncidentService.SYSTEMIC_SUBJECT, 1).getFirst().get("payload").get("subjectType").asString()).isEqualTo("TOPIC");
        jdbc.sql("UPDATE session_liveness SET last_progress_at = now()").update();
        incidents.detectTelemetrySilence();
        assertThat(incident("TELEMETRY_SILENT", IncidentService.SYSTEMIC_SUBJECT).get("status").asString()).isEqualTo("RESOLVED");
    }

    // ---------------------------------------------------------------- escalation, API
    @Test
    void unresolvedIncidentsAreEscalatedExactlyOnce() {
        String station = UUID.randomUUID().toString();
        send(STATION_T, station, EventFixtures.example("station.offline", "stationId", "stationId", station));
        awaitIncident("STATION_OUTAGE", station, "OPEN");
        assertThat(incidents.escalateOverdue()).isZero();
        jdbc.sql("UPDATE incidents SET opened_at = now() - interval '2 hours' WHERE subject_id = :s").param("s", station).update();
        assertThat(incidents.escalateOverdue()).isEqualTo(1);
        JsonNode i = incident("STATION_OUTAGE", station);
        assertThat(i.get("severity").asString()).isEqualTo("CRITICAL");
        assertThat(i.get("escalated").asBoolean()).isTrue();
        assertThat(incidents.escalateOverdue()).isZero();
        assertThat(incidents.history(java.util.UUID.fromString(i.get("id").asString()))).anyMatch(h -> h.contains("escalated HIGH -> CRITICAL"));
    }

    @Test
    void apiListFilterGetAndManualResolveAreIdempotent() throws Exception {
        String station = UUID.randomUUID().toString();
        send(STATION_T, station, EventFixtures.example("station.offline", "stationId", "stationId", station));
        awaitIncident("STATION_OUTAGE", station, "OPEN");
        String id = incident("STATION_OUTAGE", station).get("id").asString();
        mvc.perform(get("/api/v1/incidents?type=STATION_OUTAGE&status=OPEN&subjectId=" + station)).andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].incidentId").value(id)).andExpect(jsonPath("$.items[0].subjectType").value("STATION"));
        mvc.perform(get("/api/v1/incidents/" + id)).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("OPEN"));
        mvc.perform(post("/api/v1/incidents/" + id + "/resolve")).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("RESOLVED")).andExpect(jsonPath("$.resolution").value("MANUAL"));
        mvc.perform(post("/api/v1/incidents/" + id + "/resolve")).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("RESOLVED"));
        mvc.perform(get("/api/v1/incidents/" + UUID.randomUUID())).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOT_FOUND"));
        mvc.perform(post("/api/v1/incidents/" + UUID.randomUUID() + "/resolve")).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/incidents?size=999")).andExpect(status().isBadRequest());
        assertThat(jdbc.sql("SELECT count(*) FROM outbox_events WHERE event_type='incident.resolved' AND payload->'payload'->>'subjectId' = :s").param("s", station).query(Long.class).single()).isEqualTo(1);
        String prom = mvc.perform(get("/actuator/prometheus")).andReturn().getResponse().getContentAsString();
        assertThat(prom).contains("gridpulse_incidents_open").contains("gridpulse_incidents_total").contains("gridpulse_incident_recovery_seconds");
    }

    // ---------------------------------------------------------------- dead letters
    @Test
    void deadLettersAreListedReplayedOnceAndTheDlqIncidentClearsWhenDrained() throws Exception {
        String station = UUID.randomUUID().toString();
        var ev = EventFixtures.example("station.offline", "stationId", "stationId", station);
        send(STATION_T + ".dlq", station, ev); // an event that had been dead-lettered earlier (e.g. database was down)
        dlq.monitor();
        await().atMost(Duration.ofSeconds(20)).until(() -> incident("CONSUMER_DLQ", STATION_T) != null);
        JsonNode list = mapper.readTree(mvc.perform(get("/api/v1/dlq")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        JsonNode entry = null;
        for (JsonNode n : list.get("items")) if (STATION_T.equals(n.get("originalTopic").asString())) entry = n;
        assertThat(entry).isNotNull();
        assertThat(entry.get("unreplayed").asInt()).isGreaterThanOrEqualTo(1);

        String body = "{\"partition\":0,\"fromOffset\":0,\"maxRecords\":10}";
        String replayId = mapper.readTree(mvc.perform(post("/api/v1/dlq/" + STATION_T + ".dlq/replay").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString()).get("replayId").asString();
        await().atMost(Duration.ofSeconds(60)).until(() -> !"RUNNING".equals(mapper.readTree(mvc.perform(get("/api/v1/replays/" + replayId)).andReturn().getResponse().getContentAsString()).get("status").asString()));
        JsonNode rep = mapper.readTree(mvc.perform(get("/api/v1/replays/" + replayId)).andReturn().getResponse().getContentAsString());
        assertThat(rep.get("status").asString()).isEqualTo("COMPLETED");
        assertThat(rep.get("republished").asInt()).isGreaterThanOrEqualTo(1);

        awaitIncident("STATION_OUTAGE", station, "OPEN");                       // the replayed event had its business effect
        try (KafkaTestClient k = KafkaTestClient.forSharedKafka()) {
            var recs = k.readUntil(STATION_T, l -> l.stream().anyMatch(r -> r.headers().lastHeader("x-replay") != null), Duration.ofSeconds(20));
            var replayed = recs.stream().filter(r -> station.equals(r.key()) && r.headers().lastHeader("x-replay") != null).findFirst().orElseThrow();
            assertThat(new String(replayed.headers().lastHeader("x-replay").value(), StandardCharsets.UTF_8)).isEqualTo("true");
            assertThat(replayed.value()).isEqualTo(ev.toString());
        }
        // Replaying the same range again must not publish again (ledger) and must not create a second incident.
        String again = mapper.readTree(mvc.perform(post("/api/v1/dlq/" + STATION_T + ".dlq/replay").contentType(MediaType.APPLICATION_JSON).content(body)).andReturn().getResponse().getContentAsString()).get("replayId").asString();
        await().atMost(Duration.ofSeconds(60)).until(() -> !"RUNNING".equals(mapper.readTree(mvc.perform(get("/api/v1/replays/" + again)).andReturn().getResponse().getContentAsString()).get("status").asString()));
        JsonNode rep2 = mapper.readTree(mvc.perform(get("/api/v1/replays/" + again)).andReturn().getResponse().getContentAsString());
        assertThat(rep2.get("republished").asInt()).isZero();
        assertThat(rep2.get("skipped").asInt()).isGreaterThanOrEqualTo(1);
        assertThat(incidentCount("STATION_OUTAGE", station)).isEqualTo(1);

        dlq.monitor();
        assertThat(incident("CONSUMER_DLQ", STATION_T).get("status").asString()).as("drained => resolved").isEqualTo("RESOLVED");
        mvc.perform(post("/api/v1/dlq/not.a.dlq.topic/replay").contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/dlq/" + STATION_T + ".dlq/replay").contentType(MediaType.APPLICATION_JSON).content("{\"maxRecords\":0}")).andExpect(status().isBadRequest());
    }

    @Test
    void poisonMessageOnAnObservedTopicIsDeadLetteredAndTheConsumerKeepsRunning() throws Exception {
        String poisonKey = "poison-" + UUID.randomUUID();
        try (KafkaTestClient k = KafkaTestClient.forSharedKafka()) {
            k.send(GRID_T, poisonKey, "{\"garbage\":true}");
            var dlqRecs = k.readUntil(GRID_T + ".dlq", l -> l.stream().anyMatch(r -> poisonKey.equals(r.key())), Duration.ofSeconds(30));
            assertThat(dlqRecs.stream().anyMatch(r -> poisonKey.equals(r.key()))).isTrue();
        }
        String feeder = UUID.randomUUID().toString();
        send(GRID_T, feeder, EventFixtures.example("grid.capacity.changed", "feederId", "feederId", feeder, "previousCapacityKw", 500.0, "newCapacityKw", 100.0));
        awaitIncident("CAPACITY_REDUCTION", feeder, "OPEN");
    }

    // ---------------------------------------------------------------- reconciliation (owners mocked at the OwnerApi boundary)
    static final ObjectMapper PLAIN = tools.jackson.databind.json.JsonMapper.builder().build();
    static JsonNode node(String json) { return PLAIN.readTree(json); }

    @Test
    void orphanReservationIsRepairedOnlyOnTheSecondObservation() throws Exception {
        UUID res = UUID.randomUUID(), ses = UUID.randomUUID();
        when(owners.listReservations(eq("CONFIRMED"), anyInt())).thenReturn(List.of(node("{\"reservationId\":\"" + res + "\",\"sessionId\":\"" + ses + "\",\"status\":\"CONFIRMED\"}")));
        when(owners.getSession(ses)).thenReturn(Optional.of(node("{\"sessionId\":\"" + ses + "\",\"status\":\"COMPLETED\"}")));
        JsonNode run1 = runReconciliation(false);
        assertThat(outcomes(run1, "R1")).containsExactly("OBSERVED");
        verify(owners, never()).releaseReservation(any(), any());
        JsonNode run2 = runReconciliation(false);
        assertThat(outcomes(run2, "R1")).containsExactly("REPAIRED");
        verify(owners, times(1)).releaseReservation(res, "MANUAL_RECONCILIATION");
        assertThat(jdbc.sql("SELECT count(*) FROM incidents WHERE type='RESERVATION_ORPHAN' AND status='RESOLVED' AND resolution='REPAIRED_BY_RECONCILIATION'").query(Long.class).single()).isEqualTo(1);
        when(owners.listReservations(eq("CONFIRMED"), anyInt())).thenReturn(List.of());
        assertThat(outcomes(runReconciliation(false), "R1")).isEmpty();
    }

    @Test
    void dryRunReportsWouldRepairWithoutTouchingAnything() throws Exception {
        UUID res = UUID.randomUUID(), ses = UUID.randomUUID();
        when(owners.listReservations(eq("CONFIRMED"), anyInt())).thenReturn(List.of(node("{\"reservationId\":\"" + res + "\",\"sessionId\":\"" + ses + "\"}")));
        when(owners.getSession(ses)).thenReturn(Optional.empty()); // unknown session
        assertThat(outcomes(runReconciliation(false), "R1")).containsExactly("OBSERVED");
        long obsBefore = jdbc.sql("SELECT count(*) FROM reconciliation_observations").query(Long.class).single();
        assertThat(outcomes(runReconciliation(true), "R1")).containsExactly("WOULD_REPAIR");
        verify(owners, never()).releaseReservation(any(), any());
        assertThat(jdbc.sql("SELECT count(*) FROM reconciliation_observations").query(Long.class).single()).isEqualTo(obsBefore);
    }

    @Test
    void inconsistenciesThatResolveThemselvesAreNeverRepaired() throws Exception {
        UUID res = UUID.randomUUID(), ses = UUID.randomUUID();
        when(owners.listReservations(eq("CONFIRMED"), anyInt())).thenReturn(List.of(node("{\"reservationId\":\"" + res + "\",\"sessionId\":\"" + ses + "\"}")));
        when(owners.getSession(ses)).thenReturn(Optional.empty());
        assertThat(outcomes(runReconciliation(false), "R1")).containsExactly("OBSERVED");
        when(owners.getSession(ses)).thenReturn(Optional.of(node("{\"sessionId\":\"" + ses + "\",\"status\":\"CHARGING\"}"))); // the in-flight event landed
        assertThat(outcomes(runReconciliation(false), "R1")).isEmpty();
        when(owners.getSession(ses)).thenReturn(Optional.empty());
        assertThat(outcomes(runReconciliation(false), "R1")).as("seen again = first observation again").containsExactly("OBSERVED");
        verify(owners, never()).releaseReservation(any(), any());
    }

    @Test
    void orphanClaimsSessionsWithoutReservationAndStuckSessionsAreRepairedViaOwnerApis() throws Exception {
        UUID charger = UUID.randomUUID(), ghost = UUID.randomUUID(), noRes = UUID.randomUUID(), res = UUID.randomUUID(), stuck = UUID.randomUUID(), late = UUID.randomUUID();
        when(owners.listClaims(eq("CONFIRMED"), anyInt())).thenReturn(List.of(node("{\"chargerId\":\"" + charger + "\",\"sessionId\":\"" + ghost + "\"}")));
        when(owners.getSession(ghost)).thenReturn(Optional.of(node("{\"status\":\"CANCELLED\"}")));
        String old = java.time.Instant.now().minusSeconds(3600).toString(), past = java.time.Instant.now().minusSeconds(600).toString();
        when(owners.listActiveSessions(anyInt())).thenReturn(List.of(
                node("{\"sessionId\":\"" + noRes + "\",\"status\":\"CHARGING\",\"reservationId\":\"" + res + "\",\"updatedAt\":\"" + old + "\",\"departureAt\":\"" + old + "\"}"),
                node("{\"sessionId\":\"" + stuck + "\",\"status\":\"RESERVED\",\"updatedAt\":\"" + old + "\",\"departureAt\":\"2099-01-01T00:00:00Z\"}"),
                node("{\"sessionId\":\"" + late + "\",\"status\":\"WAITING\",\"updatedAt\":\"" + past + "\",\"departureAt\":\"" + past + "\"}")));
        when(owners.getReservation(res)).thenReturn(Optional.of(node("{\"reservationId\":\"" + res + "\",\"status\":\"RELEASED\"}")));
        runReconciliation(false);
        JsonNode run2 = runReconciliation(false);
        assertThat(outcomes(run2, "R3")).containsExactly("REPAIRED");
        assertThat(outcomes(run2, "R2")).containsExactly("REPAIRED");
        assertThat(outcomes(run2, "R5")).containsExactlyInAnyOrder("REPAIRED", "REPAIRED");
        verify(owners).releaseClaim(charger, ghost);
        verify(owners).cancelSession(noRes, "RECONCILIATION");
        verify(owners).cancelSession(stuck, "RECONCILIATION");
        verify(owners).cancelSession(late, "RECONCILIATION");
    }

    @Test
    void feederAuditMismatchIsEscalatedImmediatelyAndNeverAutoRepaired() throws Exception {
        UUID feeder = UUID.randomUUID();
        when(owners.listFeeders(anyInt())).thenReturn(List.of(node("{\"feederId\":\"" + feeder + "\"}")));
        when(owners.auditFeeder(feeder)).thenReturn(node("{\"consistent\":false,\"capacityKw\":100,\"storedCommittedKw\":90,\"recomputedCommittedKw\":120}"));
        JsonNode run = runReconciliation(false);
        assertThat(outcomes(run, "R4")).containsExactly("ESCALATED");
        JsonNode i = incident("RESERVATION_ORPHAN", feeder.toString());
        assertThat(i.get("severity").asString()).isEqualTo("CRITICAL");
        assertThat(i.get("status").asString()).isEqualTo("OPEN");
        verify(owners, never()).releaseReservation(any(), any());
    }

    @Test
    void unavailableOwnersYieldFailedFindingsWhileOtherChecksStillRun() throws Exception {
        when(owners.listReservations(any(), anyInt())).thenThrow(new OwnerUnavailableException("grid unavailable", null));
        UUID charger = UUID.randomUUID(), ghost = UUID.randomUUID();
        when(owners.listClaims(eq("CONFIRMED"), anyInt())).thenReturn(List.of(node("{\"chargerId\":\"" + charger + "\",\"sessionId\":\"" + ghost + "\"}")));
        when(owners.getSession(ghost)).thenReturn(Optional.empty());
        JsonNode run = runReconciliation(false);
        assertThat(outcomes(run, "R1")).containsExactly("FAILED");
        assertThat(outcomes(run, "R3")).containsExactly("OBSERVED");
    }

    @Test
    void aFailedRepairKeepsTheObservationAndIsRetriedNextRun() throws Exception {
        UUID res = UUID.randomUUID(), ses = UUID.randomUUID();
        when(owners.listReservations(eq("CONFIRMED"), anyInt())).thenReturn(List.of(node("{\"reservationId\":\"" + res + "\",\"sessionId\":\"" + ses + "\"}")));
        when(owners.getSession(ses)).thenReturn(Optional.empty());
        runReconciliation(false);
        doThrow(new OwnerUnavailableException("grid down", null)).when(owners).releaseReservation(res, "MANUAL_RECONCILIATION");
        assertThat(outcomes(runReconciliation(false), "R1")).containsExactly("FAILED");
        org.mockito.Mockito.doNothing().when(owners).releaseReservation(res, "MANUAL_RECONCILIATION");
        assertThat(outcomes(runReconciliation(false), "R1")).containsExactly("REPAIRED");
    }

    @Test
    void onlyOneRunMayBeRunningAtATime() throws Exception {
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        when(owners.listReservations(any(), anyInt())).thenAnswer(inv -> { release.await(20, java.util.concurrent.TimeUnit.SECONDS); return List.of(); });
        mvc.perform(post("/api/v1/reconciliation/runs")).andExpect(status().isAccepted());
        mvc.perform(post("/api/v1/reconciliation/runs")).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CONFLICT"));
        release.countDown();
        await().atMost(Duration.ofSeconds(30)).until(() -> jdbc.sql("SELECT count(*) FROM reconciliation_runs WHERE status = 'RUNNING'").query(Long.class).single() == 0);
        mvc.perform(get("/api/v1/reconciliation/runs")).andExpect(status().isOk()).andExpect(jsonPath("$.items[0].status").value("COMPLETED"));
        mvc.perform(get("/api/v1/reconciliation/runs/" + UUID.randomUUID())).andExpect(status().isNotFound());
    }
}
