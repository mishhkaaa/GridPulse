package com.gridpulse.metering;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.gridpulse.testsupport.EventFixtures;
import com.gridpulse.testsupport.KafkaTestClient;
import com.gridpulse.testsupport.SchemaAssertions;
import com.gridpulse.testsupport.SharedInfra;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

@SpringBootTest(properties = {"gridpulse.metering.progress-min-interval-ms=60000"})
@AutoConfigureMockMvc
class MeteringIT {
    static final SharedInfra.Db DB = SharedInfra.newDatabase();
    static final String TELEMETRY = MeteringConsumers.TELEMETRY_TOPIC;
    static final String SESSION = MeteringConsumers.SESSION_TOPIC;
    static final String PROGRESS = ProgressEmitter.TOPIC;

    static {
        try (KafkaTestClient k = KafkaTestClient.forSharedKafka()) {
            k.createTopics(3, TELEMETRY, SESSION, PROGRESS);
            k.createTopics(1, TELEMETRY + ".dlq", SESSION + ".dlq");
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        SharedInfra.springProperties(DB, true).forEach((k, v) -> r.add(k, () -> v));
    }

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired ObjectMapper mapper;
    @Autowired KafkaListenerEndpointRegistry registry;
    @MockitoSpyBean LoadCache loadCache;

    // ---------------------------------------------------------------- helpers
    static ObjectNode reading(UUID session, UUID charger, long seq, double power, double cumulative, double soc, Instant at) {
        return EventFixtures.example("meter.reading.recorded", "sessionId", "sessionId", session.toString(), "chargerId", charger.toString(), "seq", seq,
                "powerKw", power, "cumulativeEnergyKwh", cumulative, "socPercent", soc, "measuredAt", at.toString());
    }

    static void send(KafkaTestClient k, UUID session, JsonNode ev) { k.send(TELEMETRY, session.toString(), ev.toString()); }

    static ObjectNode started(UUID session, UUID charger, UUID feeder, double energyKwh) {
        return EventFixtures.example("charging.started", "sessionId", "sessionId", session.toString(), "chargerId", charger.toString(),
                "feederId", feeder.toString(), "energyRequestedKwh", energyKwh);
    }

    long readingCount(UUID s) { return jdbc.sql("SELECT count(*) FROM meter_readings WHERE session_id = :s").param("s", s).query(Long.class).single(); }

    List<JsonNode> progressEvents(UUID session, int atLeast, Duration wait) {
        try (KafkaTestClient k = KafkaTestClient.forSharedKafka()) {
            var recs = k.readUntil(PROGRESS, l -> l.stream().filter(r -> session.toString().equals(r.key())).count() >= atLeast, wait);
            return recs.stream().filter(r -> session.toString().equals(r.key())).map(r -> {
                SchemaAssertions.assertValid(r.value());
                return mapper.readTree(r.value());
            }).toList();
        }
    }

    // ---------------------------------------------------------------- tests
    @Test
    void duplicatesAndRedeliveriesDoNotDoubleCountEnergy() throws Exception {
        UUID s = UUID.randomUUID(), c = UUID.randomUUID(), f = UUID.randomUUID();
        Instant t = Instant.now().minusSeconds(60);
        try (KafkaTestClient k = KafkaTestClient.forSharedKafka()) {
            k.send(SESSION, s.toString(), started(s, c, f, 100.0).toString());
            for (int round = 0; round < 3; round++) { // the exact same three events, delivered three times
                for (int i = 1; i <= 3; i++) send(k, s, reading(s, c, i, 7.0, i * 0.5, 20 + i, t.plusSeconds(i)).deepCopy().put("eventId", "00000000-0000-4000-8000-00000000000" + i));
            }
        }
        await().atMost(Duration.ofSeconds(40)).until(() -> readingCount(s) == 3);
        Thread.sleep(1500);
        assertThat(readingCount(s)).isEqualTo(3);
        mvc.perform(get("/api/v1/metering/sessions/" + s + "/summary")).andExpect(status().isOk())
                .andExpect(jsonPath("$.readingCount").value(3)).andExpect(jsonPath("$.lastSeq").value(3))
                .andExpect(jsonPath("$.deliveredEnergyKwh").value(1.5)).andExpect(jsonPath("$.gapCount").value(0));
        assertThat(jdbc.sql("SELECT delivered_energy_kwh FROM session_meter_state WHERE session_id = :s").param("s", s).query(java.math.BigDecimal.class).single()).isEqualByComparingTo("1.5");
    }

    @Test
    void outOfOrderReadingsAreAllStoredAndLatestFollowsHighestSeq() throws Exception {
        UUID s = UUID.randomUUID(), c = UUID.randomUUID(), f = UUID.randomUUID();
        Instant t = Instant.now().minusSeconds(120);
        try (KafkaTestClient k = KafkaTestClient.forSharedKafka()) {
            k.send(SESSION, s.toString(), started(s, c, f, 100.0).toString());
            send(k, s, reading(s, c, 3, 9.0, 3.0, 40, t.plusSeconds(3)));
            send(k, s, reading(s, c, 1, 5.0, 1.0, 20, t.plusSeconds(1)));
            send(k, s, reading(s, c, 2, 6.0, 2.0, 30, t.plusSeconds(2)));
        }
        await().atMost(Duration.ofSeconds(40)).until(() -> readingCount(s) == 3);
        mvc.perform(get("/api/v1/metering/sessions/" + s + "/summary")).andExpect(jsonPath("$.latestPowerKw").value(9.0))
                .andExpect(jsonPath("$.latestSocPercent").value(40.0)).andExpect(jsonPath("$.deliveredEnergyKwh").value(3.0)).andExpect(jsonPath("$.gapCount").value(0));
        mvc.perform(get("/api/v1/metering/readings?sessionId=" + s)).andExpect(jsonPath("$.items[0].seq").value(1)).andExpect(jsonPath("$.items[2].seq").value(3));
    }

    @Test
    void gapsAreReportedNotRepaired() throws Exception {
        UUID s = UUID.randomUUID(), c = UUID.randomUUID();
        Instant t = Instant.now().minusSeconds(60);
        try (KafkaTestClient k = KafkaTestClient.forSharedKafka()) {
            for (long seq : new long[]{1, 2, 5}) send(k, s, reading(s, c, seq, 7.0, seq * 0.1, 30, t.plusSeconds(seq)));
        }
        await().atMost(Duration.ofSeconds(40)).until(() -> readingCount(s) == 3);
        mvc.perform(get("/api/v1/metering/sessions/" + s + "/summary")).andExpect(jsonPath("$.gapCount").value(2)).andExpect(jsonPath("$.lastSeq").value(5));
    }

    @Test
    void readingsBeforeSessionContextAreParkedThenRebuiltOnStarted() throws Exception {
        UUID s = UUID.randomUUID(), c = UUID.randomUUID(), f = UUID.randomUUID();
        Instant t = Instant.now().minusSeconds(60);
        try (KafkaTestClient k = KafkaTestClient.forSharedKafka()) {
            for (long seq = 1; seq <= 4; seq++) send(k, s, reading(s, c, seq, 11.0, seq * 0.25, 20 + seq, t.plusSeconds(seq)));
            await().atMost(Duration.ofSeconds(40)).until(() -> readingCount(s) == 4);
            assertThat(jdbc.sql("SELECT count(*) FROM session_meter_state WHERE session_id = :s").param("s", s).query(Long.class).single()).as("no context yet").isZero();
            assertThat(progressEvents(s, 1, Duration.ofSeconds(3))).as("no progress without context").isEmpty();
            k.send(SESSION, s.toString(), started(s, c, f, 100.0).toString());
            List<JsonNode> ev = progressEvents(s, 1, Duration.ofSeconds(30));
            assertThat(ev).hasSize(1);
            JsonNode p = ev.getFirst().get("payload");
            assertThat(p.get("lastSeq").asInt()).isEqualTo(4);
            assertThat(p.get("deliveredEnergyKwh").asDouble()).isEqualTo(1.0);
            assertThat(p.get("feederId").asString()).isEqualTo(f.toString());
        }
    }

    @Test
    void progressIsRateLimitedButTargetReachedIsEmittedImmediately() throws Exception {
        UUID s = UUID.randomUUID(), c = UUID.randomUUID(), f = UUID.randomUUID();
        Instant t = Instant.now().minusSeconds(120);
        try (KafkaTestClient k = KafkaTestClient.forSharedKafka()) {
            k.send(SESSION, s.toString(), started(s, c, f, 2.0).toString());
            await().atMost(Duration.ofSeconds(30)).until(() -> jdbc.sql("SELECT count(*) FROM session_meter_state WHERE session_id = :s").param("s", s).query(Long.class).single() == 1);
            for (long seq = 1; seq <= 40; seq++) send(k, s, reading(s, c, seq, 7.0, seq * 0.04, 30, t.plusSeconds(seq))); // 1.6 kWh < 2.0 target
            await().atMost(Duration.ofSeconds(40)).until(() -> readingCount(s) == 40);
            List<JsonNode> before = progressEvents(s, 1, Duration.ofSeconds(8));
            assertThat(before.size()).as("40 readings -> far fewer progress events (first + at most a few more)").isBetween(1, 3);
            for (long seq = 41; seq <= 60; seq++) send(k, s, reading(s, c, seq, 7.0, seq * 0.04, 40, t.plusSeconds(seq))); // crosses 2.0
            List<JsonNode> after = progressEvents(s, before.size() + 1, Duration.ofSeconds(30));
            assertThat(after.size()).isGreaterThan(before.size());
            JsonNode last = after.getLast().get("payload");
            assertThat(last.get("deliveredEnergyKwh").asDouble()).isGreaterThanOrEqualTo(2.0);
            assertThat(after.size()).as("no flood of events past the target").isLessThanOrEqualTo(before.size() + 2);
        }
    }

    @Test
    void poisonReadingsAreDeadLetteredIndividuallyWhileValidOnesInTheSameBatchAreStored() throws Exception {
        UUID s = UUID.randomUUID(), c = UUID.randomUUID();
        Instant t = Instant.now().minusSeconds(30);
        String poisonKey = "poison-" + UUID.randomUUID();
        try (KafkaTestClient k = KafkaTestClient.forSharedKafka()) {
            send(k, s, reading(s, c, 1, 7.0, 0.1, 20, t));
            k.send(TELEMETRY, poisonKey, "this is not json");
            k.send(TELEMETRY, poisonKey + "-b", reading(s, c, 99, -5.0, 0.1, 20, t).toString());                       // negative power
            k.send(TELEMETRY, poisonKey + "-c", reading(s, c, 98, 7.0, 0.1, 20, Instant.now().minus(Duration.ofDays(30))).toString()); // older than retention
            send(k, s, reading(s, c, 2, 7.0, 0.2, 21, t.plusSeconds(1)));
            var dlq = k.readUntil(TELEMETRY + ".dlq", l -> l.stream().filter(r -> r.key() != null && r.key().startsWith(poisonKey)).count() >= 3, Duration.ofSeconds(40));
            assertThat(dlq.stream().filter(r -> r.key() != null && r.key().startsWith(poisonKey)).count()).isEqualTo(3);
        }
        await().atMost(Duration.ofSeconds(30)).until(() -> readingCount(s) == 2);
        assertThat(jdbc.sql("SELECT count(*) FROM meter_readings WHERE session_id = :s AND seq IN (98, 99)").param("s", s).query(Long.class).single()).isZero();
    }

    @Test
    void readingsAfterTheSessionEndedAreStoredButCauseNoProgressEvents() throws Exception {
        UUID s = UUID.randomUUID(), c = UUID.randomUUID(), f = UUID.randomUUID();
        Instant t = Instant.now().minusSeconds(60);
        try (KafkaTestClient k = KafkaTestClient.forSharedKafka()) {
            k.send(SESSION, s.toString(), started(s, c, f, 100.0).toString());
            send(k, s, reading(s, c, 1, 7.0, 0.5, 21, t));
            progressEvents(s, 1, Duration.ofSeconds(30));
            k.send(SESSION, s.toString(), EventFixtures.example("charging.completed", "sessionId", "sessionId", s.toString()).toString());
            await().atMost(Duration.ofSeconds(30)).until(() -> "FINALIZED".equals(jdbc.sql("SELECT status FROM session_meter_state WHERE session_id = :s").param("s", s).query(String.class).optional().orElse("")));
            send(k, s, reading(s, c, 2, 7.0, 0.9, 22, t.plusSeconds(1)));
            await().atMost(Duration.ofSeconds(30)).until(() -> readingCount(s) == 2);
            assertThat(progressEvents(s, 2, Duration.ofSeconds(5))).hasSize(1);
        }
        assertThat(jdbc.sql("SELECT delivered_energy_kwh FROM session_meter_state WHERE session_id = :s").param("s", s).query(java.math.BigDecimal.class).single()).isEqualByComparingTo("0.5");
    }

    @Test
    void consumerRestartLosesNothingAndDuplicatesNothing() throws Exception {
        UUID s = UUID.randomUUID(), c = UUID.randomUUID();
        Instant t = Instant.now().minusSeconds(600);
        var container = registry.getListenerContainers().stream().filter(x -> TELEMETRY.equals(x.getContainerProperties().getTopics()[0])).findFirst().orElseThrow();
        try (KafkaTestClient k = KafkaTestClient.forSharedKafka()) {
            for (long seq = 1; seq <= 50; seq++) send(k, s, reading(s, c, seq, 7.0, seq * 0.01, 30, t.plusSeconds(seq)));
            await().atMost(Duration.ofSeconds(40)).until(() -> readingCount(s) == 50);
            container.stop();                                      // consumer "crashes"
            for (long seq = 51; seq <= 250; seq++) send(k, s, reading(s, c, seq, 7.0, seq * 0.01, 30, t.plusSeconds(seq)));
            for (long seq = 1; seq <= 20; seq++) send(k, s, reading(s, c, seq, 7.0, seq * 0.01, 30, t.plusSeconds(seq))); // plus redelivered old ones
            Thread.sleep(1000);
            assertThat(readingCount(s)).as("nothing consumed while stopped").isEqualTo(50);
            container.start();                                     // restart: resumes from the committed offset
            await().atMost(Duration.ofSeconds(60)).until(() -> readingCount(s) == 250);
        }
        assertThat(jdbc.sql("SELECT count(DISTINCT seq) FROM meter_readings WHERE session_id = :s").param("s", s).query(Long.class).single()).isEqualTo(250);
    }

    @Test
    void readingsLandInDailyPartitionsAndFutureDaysAreCreatedOnDemand() throws Exception {
        UUID s = UUID.randomUUID(), c = UUID.randomUUID();
        Instant yesterday = Instant.now().minus(Duration.ofDays(2));
        try (KafkaTestClient k = KafkaTestClient.forSharedKafka()) {
            send(k, s, reading(s, c, 1, 7.0, 0.1, 20, yesterday));
            send(k, s, reading(s, c, 2, 7.0, 0.2, 20, Instant.now().plus(Duration.ofHours(20))));
        }
        await().atMost(Duration.ofSeconds(40)).until(() -> readingCount(s) == 2);
        long partitions = jdbc.sql("SELECT count(*) FROM pg_inherits i JOIN pg_class p ON p.oid = i.inhparent WHERE p.relname = 'meter_readings'").query(Long.class).single();
        assertThat(partitions).isGreaterThanOrEqualTo(4);
    }

    @Test
    void feederLoadIsServedFromRedisAndFallsBackToPostgresMarkedStale() throws Exception {
        UUID s = UUID.randomUUID(), c = UUID.randomUUID(), f = UUID.randomUUID();
        try (KafkaTestClient k = KafkaTestClient.forSharedKafka()) {
            mvc.perform(get("/api/v1/metering/feeders/" + f + "/load")).andExpect(status().isNotFound());
            k.send(SESSION, s.toString(), started(s, c, f, 100.0).toString());
            send(k, s, reading(s, c, 1, 7.5, 0.1, 30, Instant.now()));
            await().atMost(Duration.ofSeconds(40)).untilAsserted(() ->
                    mvc.perform(get("/api/v1/metering/feeders/" + f + "/load")).andExpect(status().isOk()).andExpect(jsonPath("$.measuredKw").value(7.5))
                            .andExpect(jsonPath("$.activeSessions").value(1)).andExpect(jsonPath("$.stale").value(false)));
            doReturn(Optional.empty()).when(loadCache).read(any(), any()); // Redis "down"
            mvc.perform(get("/api/v1/metering/feeders/" + f + "/load")).andExpect(status().isOk()).andExpect(jsonPath("$.measuredKw").value(7.5)).andExpect(jsonPath("$.stale").value(true));
        }
    }

    @Test
    void apiValidationAndUnknowns() throws Exception {
        mvc.perform(get("/api/v1/metering/readings")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("MALFORMED_REQUEST"));
        mvc.perform(get("/api/v1/metering/sessions/" + UUID.randomUUID() + "/summary")).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/metering/readings?sessionId=" + UUID.randomUUID() + "&size=999")).andExpect(status().isBadRequest());
        String prom = mvc.perform(get("/actuator/prometheus")).andReturn().getResponse().getContentAsString();
        assertThat(prom).contains("gridpulse_meter_readings_ingested_total").contains("gridpulse_meter_readings_duplicate_total").contains("gridpulse_telemetry_ingest_lag_seconds")
                .contains("gridpulse_telemetry_batch_size").contains("gridpulse_outbox_pending");
    }
}
