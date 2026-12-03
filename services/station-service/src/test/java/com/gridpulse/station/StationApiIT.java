package com.gridpulse.station;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.gridpulse.testsupport.EventFixtures;
import com.gridpulse.testsupport.KafkaTestClient;
import com.gridpulse.testsupport.SchemaAssertions;
import com.gridpulse.testsupport.SharedInfra;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest
@AutoConfigureMockMvc
class StationApiIT {
    static final SharedInfra.Db DB = SharedInfra.newDatabase();

    static {
        try (KafkaTestClient k = KafkaTestClient.forSharedKafka()) {
            k.createTopics(3, StationService.TOPIC);
            k.createTopics(3, StationEventConsumer.SESSION_TOPIC, StationEventConsumer.INCIDENT_TOPIC);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        SharedInfra.springProperties(DB, true).forEach((k, v) -> r.add(k, () -> v));
    }

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired ObjectMapper mapper;
    @Autowired StringRedisTemplate redis;
    @Autowired LivenessService liveness;
    @Autowired ClaimService claimService;

    record Reg(String stationId, List<String> chargerIds, JsonNode json) {}

    Reg registerStation(String name, int chargers) throws Exception {
        List<String> cs = new ArrayList<>();
        for (int i = 0; i < chargers; i++) cs.add("{\"maxPowerKw\":22.0,\"connectorType\":\"CCS2\"}");
        String body = "{\"name\":\"" + name + "\",\"feederId\":\"" + UUID.randomUUID() + "\",\"chargers\":[" + String.join(",", cs) + "]}";
        String res = mvc.perform(post("/api/v1/stations").header("Idempotency-Key", UUID.randomUUID().toString()).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        JsonNode n = mapper.readTree(res);
        List<String> ids = new ArrayList<>();
        n.get("chargers").forEach(c -> ids.add(c.get("chargerId").asString()));
        return new Reg(n.get("stationId").asString(), ids, n);
    }

    List<JsonNode> stationEvents(String key, String type, int atLeast) {
        try (KafkaTestClient k = KafkaTestClient.forSharedKafka()) {
            var recs = k.readUntil(StationService.TOPIC, l -> l.stream().filter(r -> key.equals(r.key()) && r.value().contains("\"" + type + "\"")).count() >= atLeast, Duration.ofSeconds(30));
            return recs.stream().filter(r -> key.equals(r.key()) && r.value().contains("\"" + type + "\"")).map(r -> {
                SchemaAssertions.assertValid(r.value());
                return mapper.readTree(r.value());
            }).toList();
        }
    }

    String claimJson(UUID session) { return "{\"sessionId\":\"" + session + "\",\"ttlSec\":60}"; }

    @Test
    void registerCreatesAvailableChargersAndPublishesSchemaValidEvent() throws Exception {
        Reg r = registerStation("Alpha", 2);
        assertThat(r.json().get("status").asString()).isEqualTo("ONLINE");
        assertThat(r.json().get("chargers")).hasSize(2);
        assertThat(r.json().get("chargers").get(0).get("status").asString()).isEqualTo("AVAILABLE");
        JsonNode ev = stationEvents(r.stationId(), "station.registered", 1).getFirst();
        assertThat(ev.get("payload").get("chargers")).hasSize(2);
        assertThat(ev.get("payload").get("stationId").asString()).isEqualTo(r.stationId());
        mvc.perform(get("/api/v1/stations/" + r.stationId())).andExpect(status().isOk());
        mvc.perform(get("/api/v1/stations?status=ONLINE&size=5")).andExpect(status().isOk()).andExpect(jsonPath("$.items").isArray());
        mvc.perform(get("/api/v1/stations/" + UUID.randomUUID())).andExpect(status().isNotFound());
    }

    @Test
    void idempotentRegistrationAndValidation() throws Exception {
        UUID key = UUID.randomUUID();
        String body = "{\"name\":\"Idem\",\"feederId\":\"" + UUID.randomUUID() + "\",\"chargers\":[{\"maxPowerKw\":11,\"connectorType\":\"TYPE2\"}]}";
        mvc.perform(post("/api/v1/stations").header("Idempotency-Key", key.toString()).contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isCreated());
        mvc.perform(post("/api/v1/stations").header("Idempotency-Key", key.toString()).contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isOk());
        mvc.perform(post("/api/v1/stations").header("Idempotency-Key", key.toString()).contentType(MediaType.APPLICATION_JSON).content(body.replace("Idem", "Other")))
                .andExpect(status().isUnprocessableContent());
        assertThat(jdbc.sql("SELECT count(*) FROM stations WHERE name = 'Idem'").query(Long.class).single()).isEqualTo(1);
        mvc.perform(post("/api/v1/stations").header("Idempotency-Key", UUID.randomUUID().toString()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"\",\"feederId\":\"" + UUID.randomUUID() + "\",\"chargers\":[]}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    @Test
    void claimLifecycleIsIdempotentAndExclusive() throws Exception {
        Reg r = registerStation("Claims", 2);
        String c1 = r.chargerIds().get(0), c2 = r.chargerIds().get(1);
        UUID s1 = UUID.randomUUID(), s2 = UUID.randomUUID();
        mvc.perform(post("/api/v1/chargers/" + c1 + "/claims").contentType(MediaType.APPLICATION_JSON).content(claimJson(s1)))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("HELD")).andExpect(jsonPath("$.expiresAt").isNotEmpty());
        mvc.perform(post("/api/v1/chargers/" + c1 + "/claims").contentType(MediaType.APPLICATION_JSON).content(claimJson(s1))).andExpect(status().isOk());
        mvc.perform(post("/api/v1/chargers/" + c1 + "/claims").contentType(MediaType.APPLICATION_JSON).content(claimJson(s2)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CHARGER_UNAVAILABLE"));
        mvc.perform(post("/api/v1/chargers/" + c2 + "/claims").contentType(MediaType.APPLICATION_JSON).content(claimJson(s1)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CONFLICT"));
        mvc.perform(get("/api/v1/chargers/" + c1)).andExpect(jsonPath("$.status").value("OCCUPIED"));
        mvc.perform(post("/api/v1/chargers/" + UUID.randomUUID() + "/claims").contentType(MediaType.APPLICATION_JSON).content(claimJson(s2))).andExpect(status().isNotFound());
        mvc.perform(delete("/api/v1/chargers/" + c1 + "/claims/" + s1)).andExpect(status().isNoContent());
        mvc.perform(delete("/api/v1/chargers/" + c1 + "/claims/" + s1)).andExpect(status().isNoContent());
        mvc.perform(get("/api/v1/chargers/" + c1)).andExpect(jsonPath("$.status").value("AVAILABLE"));
        mvc.perform(post("/api/v1/chargers/" + c1 + "/claims").contentType(MediaType.APPLICATION_JSON).content(claimJson(s2))).andExpect(status().isCreated());
        mvc.perform(get("/api/v1/claims?status=HELD&sessionId=" + s2)).andExpect(jsonPath("$.items.length()").value(1));
    }

    @Test
    void thirtyConcurrentClaimsOnOneChargerHaveExactlyOneWinner() throws Exception {
        String charger = registerStation("Race", 1).chargerIds().getFirst();
        int n = 30;
        ExecutorService pool = Executors.newFixedThreadPool(15);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Integer>> fs = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            UUID session = UUID.randomUUID();
            fs.add(pool.submit(() -> {
                go.await();
                return mvc.perform(post("/api/v1/chargers/" + charger + "/claims").contentType(MediaType.APPLICATION_JSON).content(claimJson(session))).andReturn().getResponse().getStatus();
            }));
        }
        go.countDown();
        int created = 0, conflicts = 0;
        for (var f : fs) { int s = f.get(); if (s == 201) created++; else if (s == 409) conflicts++; else throw new AssertionError("status " + s); }
        pool.shutdown();
        assertThat(created).isEqualTo(1);
        assertThat(conflicts).isEqualTo(n - 1);
        assertThat(jdbc.sql("SELECT count(*) FROM charger_claims WHERE charger_id = :c AND status IN ('HELD','CONFIRMED')").param("c", UUID.fromString(charger)).query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void sameSessionClaimedConcurrentlyOnTheSameChargerIsIdempotent() throws Exception {
        String charger = registerStation("SameSession", 1).chargerIds().getFirst();
        UUID session = UUID.randomUUID();
        ExecutorService pool = Executors.newFixedThreadPool(10);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Integer>> fs = new ArrayList<>();
        for (int i = 0; i < 20; i++) fs.add(pool.submit(() -> { go.await(); return mvc.perform(post("/api/v1/chargers/" + charger + "/claims").contentType(MediaType.APPLICATION_JSON).content(claimJson(session))).andReturn().getResponse().getStatus(); }));
        go.countDown();
        int created = 0, ok = 0;
        for (var f : fs) { int s = f.get(); if (s == 201) created++; else if (s == 200) ok++; else throw new AssertionError("status " + s); }
        pool.shutdown();
        assertThat(created).isEqualTo(1);
        assertThat(ok).isEqualTo(19);
    }

    @Test
    void faultedChargerCannotBeClaimedAndFaultEventsAreIdempotent() throws Exception {
        Reg r = registerStation("Fault", 1);
        String c = r.chargerIds().getFirst();
        mvc.perform(post("/api/v1/chargers/" + c + "/fault").contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"DISCONNECTED\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("FAULTED"));
        mvc.perform(post("/api/v1/chargers/" + c + "/fault")).andExpect(status().isOk());
        mvc.perform(post("/api/v1/chargers/" + c + "/claims").contentType(MediaType.APPLICATION_JSON).content(claimJson(UUID.randomUUID())))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CHARGER_UNAVAILABLE"));
        List<JsonNode> faulted = stationEvents(r.stationId(), "charger.faulted", 1);
        assertThat(faulted).hasSize(1);
        assertThat(faulted.getFirst().get("aggregateId").asString()).isEqualTo(c);
        assertThat(faulted.getFirst().get("payload").get("reason").asString()).isEqualTo("DISCONNECTED");
        mvc.perform(post("/api/v1/chargers/" + c + "/recover")).andExpect(jsonPath("$.status").value("AVAILABLE"));
        mvc.perform(post("/api/v1/chargers/" + c + "/recover")).andExpect(status().isOk());
        assertThat(stationEvents(r.stationId(), "charger.recovered", 1)).hasSize(1);
    }

    @Test
    void manualOfflineIsNotRevivedByHeartbeatButTimeoutOfflineIs() throws Exception {
        Reg r = registerStation("Manual", 2);
        mvc.perform(post("/api/v1/stations/" + r.stationId() + "/offline")).andExpect(jsonPath("$.status").value("OFFLINE"))
                .andExpect(jsonPath("$.chargers[0].status").value("OFFLINE"));
        mvc.perform(post("/api/v1/stations/" + r.stationId() + "/offline")).andExpect(status().isOk());
        mvc.perform(post("/api/v1/stations/" + r.stationId() + "/heartbeat")).andExpect(status().isNoContent());
        mvc.perform(get("/api/v1/stations/" + r.stationId())).andExpect(jsonPath("$.status").value("OFFLINE"));
        mvc.perform(post("/api/v1/chargers/" + r.chargerIds().getFirst() + "/claims").contentType(MediaType.APPLICATION_JSON).content(claimJson(UUID.randomUUID())))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CHARGER_UNAVAILABLE"));
        mvc.perform(post("/api/v1/stations/" + r.stationId() + "/online")).andExpect(jsonPath("$.status").value("ONLINE"));
        List<JsonNode> off = stationEvents(r.stationId(), "station.offline", 1);
        assertThat(off).hasSize(1);
        assertThat(off.getFirst().get("payload").get("reason").asString()).isEqualTo("MANUAL");
        assertThat(off.getFirst().get("payload").get("affectedChargerIds")).hasSize(2);
        assertThat(stationEvents(r.stationId(), "station.online", 1)).hasSize(1);
    }

    @Test
    void heartbeatTimeoutTakesStationOfflineOnceAndHeartbeatBringsItBack() throws Exception {
        Reg r = registerStation("Timeout", 1);
        UUID id = UUID.fromString(r.stationId());
        long now = Instant.now().toEpochMilli();
        liveness.touch(id);
        assertThat(liveness.detectOnce(now + 5_000)).as("within the 15 s timeout nothing happens").isZero();
        assertThat(liveness.detectOnce(now + 20_000)).isGreaterThanOrEqualTo(1);
        mvc.perform(get("/api/v1/stations/" + r.stationId())).andExpect(jsonPath("$.status").value("OFFLINE"));
        liveness.detectOnce(now + 25_000); // another detector pass must not produce a second offline event for THIS station (asserted below via the event count)
        List<JsonNode> off = stationEvents(r.stationId(), "station.offline", 1);
        assertThat(off).hasSize(1);
        assertThat(off.getFirst().get("payload").get("reason").asString()).isEqualTo("HEARTBEAT_TIMEOUT");
        mvc.perform(post("/api/v1/stations/" + r.stationId() + "/heartbeat")).andExpect(status().isNoContent());
        mvc.perform(get("/api/v1/stations/" + r.stationId())).andExpect(jsonPath("$.status").value("ONLINE"));
        assertThat(stationEvents(r.stationId(), "station.online", 1)).hasSize(1);
    }

    @Test
    void theGraceWindowStartsWhenTheServiceIsReadyNotWhenTheBeanWasCreated() throws Exception {
        Reg r = registerStation("SlowBoot", 1);
        UUID id = UUID.fromString(r.stationId());
        // A slow boot: the bean was created long ago, the web server only became ready now. The station's score is stale because the SERVICE was down.
        long readyAt = System.currentTimeMillis();
        liveness.markReady(readyAt);
        redis.opsForZSet().add(LivenessService.KEY, id.toString(), readyAt - 120_000);
        assertThat(liveness.detectOnce(readyAt + 5_000)).as("5 s after READINESS the 15 s grace is still running").isZero();
        mvc.perform(get("/api/v1/stations/" + r.stationId())).andExpect(jsonPath("$.status").value("ONLINE"));   // with the OLD construction-time grace this was OFFLINE
        // once the grace that started at readiness is over, a station that never heartbeated IS declared offline
        redis.opsForZSet().add(LivenessService.KEY, id.toString(), readyAt - 120_000);
        assertThat(liveness.detectOnce(readyAt + 20_000)).isGreaterThanOrEqualTo(1);
        mvc.perform(get("/api/v1/stations/" + r.stationId())).andExpect(jsonPath("$.status").value("OFFLINE"));
    }

    @Test
    void afterAServiceRestartStaleScoresAreNotHeldAgainstStationsUntilOneFullTimeoutHasPassed() throws Exception {
        Reg r = registerStation("StartupGrace", 1);
        UUID id = UUID.fromString(r.stationId());
        // Simulates what a restart leaves behind: Redis still holds a score from long ago (the service, not the station, was down).
        redis.opsForZSet().add(LivenessService.KEY, id.toString(), liveness.startedAtMs() - 120_000);
        assertThat(liveness.detectOnce(liveness.startedAtMs() + 1_000)).as("inside the grace window nothing is declared offline").isZero();
        mvc.perform(get("/api/v1/stations/" + r.stationId())).andExpect(jsonPath("$.status").value("ONLINE"));
        // The station's heartbeat reaches the new process inside the window and refreshes the score: still ONLINE afterwards.
        mvc.perform(post("/api/v1/stations/" + r.stationId() + "/heartbeat")).andExpect(status().isNoContent());
        assertThat(liveness.detectOnce(liveness.startedAtMs() + 20_000 + 1)).isZero();
        // A station that never heartbeats after the restart IS declared offline once the grace window is over.
        redis.opsForZSet().add(LivenessService.KEY, id.toString(), liveness.startedAtMs() - 120_000);
        assertThat(liveness.detectOnce(liveness.startedAtMs() + 20_000)).isGreaterThanOrEqualTo(1);
        mvc.perform(get("/api/v1/stations/" + r.stationId())).andExpect(jsonPath("$.status").value("OFFLINE"));
    }

    @Test
    void redisLossNeverCausesFalseOfflines() throws Exception {
        Reg r = registerStation("RedisLoss", 1);
        redis.getConnectionFactory().getConnection().serverCommands().flushAll();
        long now = Instant.now().toEpochMilli();
        assertThat(liveness.detectOnce(now)).as("empty Redis = fresh grace window, not an outage").isZero();
        mvc.perform(get("/api/v1/stations/" + r.stationId())).andExpect(jsonPath("$.status").value("ONLINE"));
        assertThat(liveness.detectOnce(now + 10_000)).isZero();
    }

    @Test
    void heldClaimsExpireButConfirmedOnesDoNot() throws Exception {
        Reg r = registerStation("Expiry", 2);
        UUID held = UUID.randomUUID(), confirmed = UUID.randomUUID();
        mvc.perform(post("/api/v1/chargers/" + r.chargerIds().get(0) + "/claims").contentType(MediaType.APPLICATION_JSON).content(claimJson(held))).andExpect(status().isCreated());
        mvc.perform(post("/api/v1/chargers/" + r.chargerIds().get(1) + "/claims").contentType(MediaType.APPLICATION_JSON).content(claimJson(confirmed))).andExpect(status().isCreated());
        claimService.confirm(confirmed);
        jdbc.sql("UPDATE charger_claims SET expires_at = now() - interval '1 minute' WHERE session_id = :s").param("s", held).update();
        assertThat(claimService.sweepOnce()).isGreaterThanOrEqualTo(1);
        mvc.perform(get("/api/v1/claims?sessionId=" + held)).andExpect(jsonPath("$.items[0].status").value("RELEASED"));
        mvc.perform(get("/api/v1/claims?sessionId=" + confirmed)).andExpect(jsonPath("$.items[0].status").value("CONFIRMED"));
    }

    @Test
    void sessionEventsConfirmAndReleaseClaimsExactlyOnceEvenWhenRedelivered() throws Exception {
        Reg r = registerStation("Consumer", 1);
        String charger = r.chargerIds().getFirst();
        UUID session = UUID.randomUUID();
        mvc.perform(post("/api/v1/chargers/" + charger + "/claims").contentType(MediaType.APPLICATION_JSON).content(claimJson(session))).andExpect(status().isCreated());
        try (KafkaTestClient k = KafkaTestClient.forSharedKafka()) {
            var started = EventFixtures.example("charging.started", "sessionId", "sessionId", session.toString(), "chargerId", charger);
            k.send(StationEventConsumer.SESSION_TOPIC, session.toString(), started.toString());
            k.send(StationEventConsumer.SESSION_TOPIC, session.toString(), started.toString()); // redelivery of the very same event
            await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                    assertThat(jdbc.sql("SELECT status FROM charger_claims WHERE session_id = :s").param("s", session).query(String.class).single()).isEqualTo("CONFIRMED"));
            await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                    assertThat(jdbc.sql("SELECT count(*) FROM processed_events WHERE event_id = :e").param("e", UUID.fromString(started.get("eventId").asString())).query(Long.class).single()).isEqualTo(1));

            var completed = EventFixtures.example("charging.completed", "sessionId", "sessionId", session.toString());
            k.send(StationEventConsumer.SESSION_TOPIC, session.toString(), completed.toString());
            await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                    assertThat(jdbc.sql("SELECT status FROM charger_claims WHERE session_id = :s").param("s", session).query(String.class).single()).isEqualTo("RELEASED"));
        }
        mvc.perform(get("/api/v1/chargers/" + charger)).andExpect(jsonPath("$.status").value("AVAILABLE"));
    }

    @Test
    void telemetrySilentIncidentFaultsAndRecoversTheChargerOtherIncidentsAreIgnored() throws Exception {
        Reg r = registerStation("Incident", 2);
        String silent = r.chargerIds().get(0), other = r.chargerIds().get(1);
        try (KafkaTestClient k = KafkaTestClient.forSharedKafka()) {
            var created = EventFixtures.example("incident.created", "incidentId", "type", "TELEMETRY_SILENT", "subjectType", "CHARGER", "subjectId", silent);
            var ignored = EventFixtures.example("incident.created", "incidentId", "type", "STATION_OUTAGE", "subjectType", "STATION", "subjectId", r.stationId());
            var otherCharger = EventFixtures.example("incident.created", "incidentId", "type", "CHARGER_FAULT", "subjectType", "CHARGER", "subjectId", other);
            k.send(StationEventConsumer.INCIDENT_TOPIC, "i1", created.toString());
            k.send(StationEventConsumer.INCIDENT_TOPIC, "i2", ignored.toString());
            k.send(StationEventConsumer.INCIDENT_TOPIC, "i3", otherCharger.toString());
            await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> mvc.perform(get("/api/v1/chargers/" + silent)).andExpect(jsonPath("$.status").value("FAULTED")));
            mvc.perform(get("/api/v1/chargers/" + other)).andExpect(jsonPath("$.status").value("AVAILABLE"));
            JsonNode ev = stationEvents(r.stationId(), "charger.faulted", 1).getFirst();
            assertThat(ev.get("payload").get("reason").asString()).isEqualTo("TELEMETRY_SILENT");
            assertThat(ev.get("causationId").asString()).isEqualTo(created.get("eventId").asString());

            var resolved = EventFixtures.example("incident.resolved", "incidentId", "type", "TELEMETRY_SILENT", "subjectType", "CHARGER", "subjectId", silent);
            k.send(StationEventConsumer.INCIDENT_TOPIC, "i1", resolved.toString());
            await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> mvc.perform(get("/api/v1/chargers/" + silent)).andExpect(jsonPath("$.status").value("AVAILABLE")));
        }
    }

    @Test
    void unknownChargerIncidentIsAcknowledgedWithoutRollingBackDedupe() throws Exception {
        try (KafkaTestClient k = KafkaTestClient.forSharedKafka()) {
            var event = EventFixtures.example("incident.created", "incidentId", "type", "TELEMETRY_SILENT", "subjectType", "CHARGER", "subjectId", UUID.randomUUID().toString());
            UUID eventId = UUID.fromString(event.get("eventId").asString());
            k.send(StationEventConsumer.INCIDENT_TOPIC, eventId.toString(), event.toString());
            await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                    assertThat(jdbc.sql("SELECT count(*) FROM processed_events WHERE event_id = :e").param("e", eventId).query(Long.class).single()).isEqualTo(1));
        }
    }

    @Test
    void poisonSessionEventGoesToDlqAndConsumerKeepsWorking() throws Exception {
        try (KafkaTestClient k = KafkaTestClient.forSharedKafka()) {
            k.createTopics(1, StationEventConsumer.SESSION_TOPIC + ".dlq");
            String poisonKey = "poison-" + UUID.randomUUID();
            k.send(StationEventConsumer.SESSION_TOPIC, poisonKey, "{\"not\":\"an event\"}");
            var dlq = k.readUntil(StationEventConsumer.SESSION_TOPIC + ".dlq", l -> l.stream().anyMatch(x -> poisonKey.equals(x.key())), Duration.ofSeconds(30));
            assertThat(dlq.stream().anyMatch(x -> poisonKey.equals(x.key()))).isTrue();
        }
    }

    @Test
    void metricsExposeStationAndChargerGauges() throws Exception {
        registerStation("Metrics", 1);
        String prom = mvc.perform(get("/actuator/prometheus")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(prom).contains("gridpulse_stations{").contains("gridpulse_chargers{").contains("gridpulse_claims_total").contains("gridpulse_station_availability_ratio");
    }
}
