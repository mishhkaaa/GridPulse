package com.gridpulse.vehicle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.gridpulse.testsupport.KafkaTestClient;
import com.gridpulse.testsupport.SchemaAssertions;
import com.gridpulse.testsupport.SharedInfra;
import java.time.Duration;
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
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest
@AutoConfigureMockMvc
class VehicleApiIT {
    static final SharedInfra.Db DB = SharedInfra.newDatabase();

    static {
        // production topics are created by infrastructure/kafka (kafka-init); do the same here instead of relying on auto-creation
        try (KafkaTestClient k = KafkaTestClient.forSharedKafka()) {
            k.createTopics(3, VehicleService.TOPIC);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        SharedInfra.springProperties(DB, false).forEach((k, v) -> r.add(k, () -> v));
    }

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired ObjectMapper mapper;

    static String body(String reg) {
        return "{\"registrationNumber\":\"" + reg + "\",\"batteryCapacityKwh\":60.0,\"maxChargePowerKw\":11.0,\"connectorType\":\"CCS2\",\"priorityClass\":\"STANDARD\"}";
    }

    private JsonNode register(String reg) throws Exception {
        MvcResult r = mvc.perform(post("/api/v1/vehicles").header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON).content(body(reg))).andExpect(status().isCreated()).andReturn();
        return mapper.readTree(r.getResponse().getContentAsString());
    }

    @Test
    void registerReturns201WithLocationAndPublishesSchemaValidEvent() throws Exception {
        MvcResult r = mvc.perform(post("/api/v1/vehicles").header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON).content(body("ka01ab1001")))
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", org.hamcrest.Matchers.startsWith("/api/v1/vehicles/")))
                .andExpect(jsonPath("$.registrationNumber").value("KA01AB1001"))
                .andExpect(jsonPath("$.priorityClass").value("STANDARD"))
                .andExpect(jsonPath("$.version").value(0))
                .andReturn();
        JsonNode v = mapper.readTree(r.getResponse().getContentAsString());
        String id = v.get("vehicleId").asString();
        try (KafkaTestClient k = KafkaTestClient.forSharedKafka()) {
            var recs = k.readUntil(VehicleService.TOPIC, l -> l.stream().anyMatch(x -> id.equals(x.key())), Duration.ofSeconds(30));
            var rec = recs.stream().filter(x -> id.equals(x.key())).findFirst().orElseThrow();
            SchemaAssertions.assertValid(rec.value());
            JsonNode ev = mapper.readTree(rec.value());
            assertThat(ev.get("eventType").asString()).isEqualTo("vehicle.registered");
            assertThat(ev.get("aggregateId").asString()).isEqualTo(id);
            assertThat(ev.get("payload").get("registrationNumber").asString()).isEqualTo("KA01AB1001");
        }
        mvc.perform(get("/api/v1/vehicles/" + id)).andExpect(status().isOk()).andExpect(jsonPath("$.vehicleId").value(id));
    }

    @Test
    void sameIdempotencyKeyAndBodyReplaysWith200AndCreatesOneVehicle() throws Exception {
        UUID key = UUID.randomUUID();
        String first = mvc.perform(post("/api/v1/vehicles").header("Idempotency-Key", key.toString()).contentType(MediaType.APPLICATION_JSON).content(body("KA01AB1002")))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        String second = mvc.perform(post("/api/v1/vehicles").header("Idempotency-Key", key.toString()).contentType(MediaType.APPLICATION_JSON).content(body("ka01ab1002")))
                .andExpect(status().isOk()).andExpect(header().string("Idempotent-Replay", "true")).andReturn().getResponse().getContentAsString();
        assertThat(mapper.readTree(second).get("vehicleId")).isEqualTo(mapper.readTree(first).get("vehicleId"));
        assertThat(jdbc.sql("SELECT count(*) FROM vehicles WHERE registration_number = 'KA01AB1002'").query(Long.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM outbox_events WHERE event_type = 'vehicle.registered' AND payload->'payload'->>'registrationNumber' = 'KA01AB1002'").query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void sameKeyWithDifferentBodyIs422() throws Exception {
        UUID key = UUID.randomUUID();
        mvc.perform(post("/api/v1/vehicles").header("Idempotency-Key", key.toString()).contentType(MediaType.APPLICATION_JSON).content(body("KA01AB1003"))).andExpect(status().isCreated());
        mvc.perform(post("/api/v1/vehicles").header("Idempotency-Key", key.toString()).contentType(MediaType.APPLICATION_JSON).content(body("KA01AB9999")))
                .andExpect(status().isUnprocessableContent()).andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));
    }

    @Test
    void twentyConcurrentRequestsWithOneKeyCreateExactlyOneVehicle() throws Exception {
        UUID key = UUID.randomUUID();
        ExecutorService pool = Executors.newFixedThreadPool(10);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Integer>> fs = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            fs.add(pool.submit(() -> {
                go.await();
                return mvc.perform(post("/api/v1/vehicles").header("Idempotency-Key", key.toString()).contentType(MediaType.APPLICATION_JSON).content(body("KA01AB1004")))
                        .andReturn().getResponse().getStatus();
            }));
        }
        go.countDown();
        int created = 0, replays = 0;
        for (var f : fs) {
            int s = f.get();
            if (s == 201) created++;
            else if (s == 200) replays++;
            else throw new AssertionError("unexpected status " + s);
        }
        pool.shutdown();
        assertThat(created).isEqualTo(1);
        assertThat(replays).isEqualTo(19);
        assertThat(jdbc.sql("SELECT count(*) FROM vehicles WHERE registration_number = 'KA01AB1004'").query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void duplicateRegistrationNumberWithNewKeyIs409() throws Exception {
        register("KA01AB1005");
        mvc.perform(post("/api/v1/vehicles").header("Idempotency-Key", UUID.randomUUID().toString()).contentType(MediaType.APPLICATION_JSON).content(body("KA01AB1005")))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CONFLICT"));
    }

    @Test
    void validationReportsEveryBadFieldAndMissingKeyIsMalformed() throws Exception {
        String bad = "{\"registrationNumber\":\"x\",\"batteryCapacityKwh\":-1,\"maxChargePowerKw\":999,\"connectorType\":\"CCS2\"}";
        mvc.perform(post("/api/v1/vehicles").header("Idempotency-Key", UUID.randomUUID().toString()).contentType(MediaType.APPLICATION_JSON).content(bad))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.errors.length()").value(3));
        mvc.perform(post("/api/v1/vehicles").header("Idempotency-Key", UUID.randomUUID().toString()).contentType(MediaType.APPLICATION_JSON)
                        .content(body("KA01AB1006").replace("CCS2", "SCHUKO")))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("MALFORMED_REQUEST"));
        mvc.perform(post("/api/v1/vehicles").contentType(MediaType.APPLICATION_JSON).content(body("KA01AB1006")))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("MALFORMED_REQUEST"));
    }

    @Test
    void updateBumpsVersionPublishesEventAndRejectsStaleVersion() throws Exception {
        JsonNode v = register("KA01AB1007");
        String id = v.get("vehicleId").asString();
        String upd = "{\"registrationNumber\":\"KA01AB1007\",\"batteryCapacityKwh\":75.5,\"maxChargePowerKw\":22.0,\"connectorType\":\"TYPE2\",\"priorityClass\":\"PRIORITY\",\"version\":0}";
        mvc.perform(put("/api/v1/vehicles/" + id).contentType(MediaType.APPLICATION_JSON).content(upd))
                .andExpect(status().isOk()).andExpect(jsonPath("$.version").value(1)).andExpect(jsonPath("$.priorityClass").value("PRIORITY"));
        mvc.perform(put("/api/v1/vehicles/" + id).contentType(MediaType.APPLICATION_JSON).content(upd))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CONFLICT"));
        mvc.perform(put("/api/v1/vehicles/" + UUID.randomUUID()).contentType(MediaType.APPLICATION_JSON).content(upd))
                .andExpect(status().isNotFound());
        try (KafkaTestClient k = KafkaTestClient.forSharedKafka()) {
            var recs = k.readUntil(VehicleService.TOPIC, l -> l.stream().anyMatch(x -> id.equals(x.key()) && x.value().contains("vehicle.updated")), Duration.ofSeconds(30));
            var rec = recs.stream().filter(x -> id.equals(x.key()) && x.value().contains("vehicle.updated")).findFirst().orElseThrow();
            SchemaAssertions.assertValid(rec.value());
            assertThat(mapper.readTree(rec.value()).get("payload").get("version").asInt()).isEqualTo(1);
        }
    }

    @Test
    void concurrentUpdatesWithTheSameVersionAllowExactlyOneWinner() throws Exception {
        String id = register("KA01AB1008").get("vehicleId").asString();
        String upd = "{\"registrationNumber\":\"KA01AB1008\",\"batteryCapacityKwh\":80.0,\"maxChargePowerKw\":22.0,\"connectorType\":\"CCS2\",\"version\":0}";
        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Integer>> fs = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            fs.add(pool.submit(() -> {
                go.await();
                return mvc.perform(put("/api/v1/vehicles/" + id).contentType(MediaType.APPLICATION_JSON).content(upd)).andReturn().getResponse().getStatus();
            }));
        }
        go.countDown();
        int ok = 0, conflict = 0;
        for (var f : fs) { int s = f.get(); if (s == 200) ok++; else if (s == 409) conflict++; }
        pool.shutdown();
        assertThat(ok).isEqualTo(1);
        assertThat(conflict).isEqualTo(7);
    }

    @Test
    void listIsPagedFilteredAndGetUnknownIs404() throws Exception {
        for (int i = 0; i < 3; i++) register("KA01AB20" + i + "0");
        mvc.perform(get("/api/v1/vehicles?page=0&size=2")).andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(2)).andExpect(jsonPath("$.size").value(2))
                .andExpect(jsonPath("$.totalItems").isNumber()).andExpect(jsonPath("$.totalPages").isNumber());
        mvc.perform(get("/api/v1/vehicles?size=500")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        mvc.perform(get("/api/v1/vehicles/" + UUID.randomUUID())).andExpect(status().isNotFound())
                .andExpect(header().string("Content-Type", "application/problem+json")).andExpect(jsonPath("$.code").value("NOT_FOUND"));
    }

    @Test
    void healthAndPrometheusEndpointsExposeServiceMetrics() throws Exception {
        register("KA01AB3001");
        mvc.perform(get("/actuator/health")).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("UP"));
        String prom = mvc.perform(get("/actuator/prometheus")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(prom).contains("gridpulse_vehicles_registered_total").contains("gridpulse_outbox_pending").contains("http_server_requests_seconds");
    }
}
