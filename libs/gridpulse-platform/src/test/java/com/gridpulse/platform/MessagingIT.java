package com.gridpulse.platform;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.gridpulse.platform.PlatformTestApp.TestConsumer;
import com.gridpulse.platform.messaging.EventCodec;
import com.gridpulse.platform.messaging.EventEnvelope;
import com.gridpulse.platform.messaging.EventProcessor;
import com.gridpulse.platform.messaging.OutboxWriter;
import com.gridpulse.testsupport.KafkaTestClient;
import com.gridpulse.testsupport.SchemaAssertions;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(classes = PlatformTestApp.class)
class MessagingIT extends PlatformIT {

    record VehicleRegistered(UUID vehicleId, String registrationNumber, double batteryCapacityKwh, double maxChargePowerKw,
                             String connectorType, String priorityClass) {}

    @Autowired OutboxWriter writer;
    @Autowired EventCodec codec;
    @Autowired EventProcessor processor;
    @Autowired JdbcClient jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired TestConsumer consumer;

    private EventEnvelope vehicleEvent(UUID id, String reg) {
        return codec.create("vehicle.registered", "Vehicle Service", "Vehicle", id, null,
                new VehicleRegistered(id, reg, 60.0, 11.0, "CCS2", "STANDARD"));
    }

    private static String header(ConsumerRecord<?, ?> r, String name) {
        var h = r.headers().lastHeader(name);
        return h == null ? null : new String(h.value(), StandardCharsets.UTF_8);
    }

    @Test
    void committedOutboxRowIsPublishedWithKeyHeadersAndSchemaValidEnvelope() {
        UUID vid = UUID.randomUUID();
        EventEnvelope e = vehicleEvent(vid, "KA01AB0001");
        tx.executeWithoutResult(s -> {
            jdbc.sql("INSERT INTO test_business(id, value) VALUES (:i, 'v')").param("i", vid).update();
            writer.write(TOPIC, vid.toString(), e);
        });
        try (KafkaTestClient k = KafkaTestClient.forSharedKafka()) {
            var recs = k.readUntil(TOPIC, l -> l.stream().anyMatch(r -> e.eventId().toString().equals(header(r, "x-event-id"))), Duration.ofSeconds(20));
            var rec = recs.stream().filter(r -> e.eventId().toString().equals(header(r, "x-event-id"))).findFirst().orElseThrow();
            assertThat(rec.key()).isEqualTo(vid.toString());
            assertThat(header(rec, "x-event-type")).isEqualTo("vehicle.registered");
            assertThat(header(rec, "x-correlation-id")).isEqualTo(e.correlationId().toString());
            SchemaAssertions.assertValid(rec.value());
        }
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(jdbc.sql("SELECT published_at IS NOT NULL FROM outbox_events WHERE event_id = :e").param("e", e.eventId()).query(Boolean.class).single()).isTrue());
    }

    @Test
    void rolledBackTransactionLeavesNoOutboxRowAndPublishesNothing() throws Exception {
        UUID vid = UUID.randomUUID();
        EventEnvelope e = vehicleEvent(vid, "KA01AB0002");
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> {
            jdbc.sql("INSERT INTO test_business(id, value) VALUES (:i, 'v')").param("i", vid).update();
            writer.write(TOPIC, vid.toString(), e);
            throw new IllegalStateException("business failure after outbox write");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(jdbc.sql("SELECT count(*) FROM outbox_events WHERE event_id = :e").param("e", e.eventId()).query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM test_business WHERE id = :i").param("i", vid).query(Long.class).single()).isZero();
        Thread.sleep(600);
        try (KafkaTestClient k = KafkaTestClient.forSharedKafka()) {
            assertThat(k.readAll(TOPIC, Duration.ofSeconds(2)).stream().map(r -> header(r, "x-event-id"))).doesNotContain(e.eventId().toString());
        }
    }

    @Test
    void writerOutsideATransactionFailsLoudly() {
        EventEnvelope e = vehicleEvent(UUID.randomUUID(), "KA01AB0003");
        assertThatThrownBy(() -> writer.write(TOPIC, "k", e)).hasMessageContaining("transaction");
    }

    @Test
    void eventsOfOneKeyArePublishedInWriteOrder() {
        UUID vid = UUID.randomUUID();
        List<UUID> order = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            EventEnvelope e = vehicleEvent(vid, "KA01AB" + (1000 + i));
            order.add(e.eventId());
            tx.executeWithoutResult(s -> writer.write(TOPIC, vid.toString(), e));
        }
        try (KafkaTestClient k = KafkaTestClient.forSharedKafka()) {
            var recs = k.readUntil(TOPIC, l -> l.stream().filter(r -> vid.toString().equals(r.key())).count() >= 30, Duration.ofSeconds(30));
            List<UUID> seen = recs.stream().filter(r -> vid.toString().equals(r.key())).map(r -> UUID.fromString(header(r, "x-event-id"))).toList();
            assertThat(seen).containsExactlyElementsOf(order);
        }
    }

    @Test
    void republishAfterCrashBetweenAckAndMarkIsAbsorbedByIdempotentConsumer() {
        UUID vid = UUID.randomUUID();
        EventEnvelope e = vehicleEvent(vid, "KA01AB0004");
        tx.executeWithoutResult(s -> writer.write(TOPIC, vid.toString(), e));
        await().atMost(Duration.ofSeconds(15)).until(() -> consumer.applied.stream().anyMatch(x -> x.eventId().equals(e.eventId())));
        // Simulate a relay crash after the broker ack but before published_at was stored: the row looks unpublished again.
        jdbc.sql("UPDATE outbox_events SET published_at = NULL WHERE event_id = :e").param("e", e.eventId()).update();
        try (KafkaTestClient k = KafkaTestClient.forSharedKafka()) {
            var recs = k.readUntil(TOPIC, l -> l.stream().filter(r -> e.eventId().toString().equals(header(r, "x-event-id"))).count() >= 2, Duration.ofSeconds(20));
            assertThat(recs.stream().filter(r -> e.eventId().toString().equals(header(r, "x-event-id"))).count()).as("duplicate on the wire (at-least-once)").isEqualTo(2);
        }
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(jdbc.sql("SELECT count(*) FROM processed_events WHERE event_id = :e").param("e", e.eventId()).query(Long.class).single()).isEqualTo(1));
        assertThat(consumer.applied.stream().filter(x -> x.eventId().equals(e.eventId())).count()).as("effect applied once").isEqualTo(1);
    }

    @Test
    void concurrentDuplicateDeliveryAppliesTheEffectExactlyOnce() throws Exception {
        EventEnvelope e = vehicleEvent(UUID.randomUUID(), "KA01AB0005");
        AtomicInteger effects = new AtomicInteger();
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<java.util.concurrent.Future<Boolean>> f = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            f.add(pool.submit(() -> {
                go.await();
                return processor.process("race-consumer", e, env -> effects.incrementAndGet());
            }));
        }
        go.countDown();
        int applied = 0;
        for (var x : f) if (x.get()) applied++;
        pool.shutdown();
        assertThat(applied).isEqualTo(1);
        assertThat(effects.get()).isEqualTo(1);
    }

    @Test
    void failedHandlerRollsBackTheProcessedMarkSoRetryCanSucceed() {
        EventEnvelope e = vehicleEvent(UUID.randomUUID(), "KA01AB0006");
        assertThatThrownBy(() -> processor.process("retry-consumer", e, env -> { throw new IllegalStateException("db down"); }))
                .isInstanceOf(IllegalStateException.class);
        assertThat(jdbc.sql("SELECT count(*) FROM processed_events WHERE event_id = :e").param("e", e.eventId()).query(Long.class).single()).isZero();
        assertThat(processor.process("retry-consumer", e, env -> {})).isTrue();
        assertThat(processor.process("retry-consumer", e, env -> {})).isFalse();
    }

    @Test
    void poisonMessageGoesToDlqWithoutBlockingThePartition() {
        try (KafkaTestClient k = KafkaTestClient.forSharedKafka()) {
            String poisonKey = "poison-" + UUID.randomUUID();
            k.send(TOPIC, poisonKey, "this is not json");
            UUID vid = UUID.randomUUID();
            EventEnvelope good = vehicleEvent(vid, "KA01AB0007");
            k.send(TOPIC, vid.toString(), codec.toJson(good));

            var dlq = k.readUntil(TOPIC + ".dlq", l -> l.stream().anyMatch(r -> poisonKey.equals(r.key())), Duration.ofSeconds(20));
            var rec = dlq.stream().filter(r -> poisonKey.equals(r.key())).findFirst().orElseThrow();
            assertThat(rec.value()).isEqualTo("this is not json");
            assertThat(header(rec, "x-dlq-reason")).startsWith("NON_RETRYABLE");
            assertThat(header(rec, "x-original-topic")).isEqualTo(TOPIC);
            await().atMost(Duration.ofSeconds(15)).until(() -> consumer.applied.stream().anyMatch(x -> x.eventId().equals(good.eventId())));
        }
    }

    @Test
    void transientFailureIsRetriedThenDeadLettered() {
        int before = consumer.attempts.get();
        try (KafkaTestClient k = KafkaTestClient.forSharedKafka()) {
            UUID vid = UUID.randomUUID();
            EventEnvelope bad = vehicleEvent(vid, "TRANSIENT_FAIL");
            k.send(TOPIC, vid.toString(), codec.toJson(bad));
            var dlq = k.readUntil(TOPIC + ".dlq", l -> l.stream().anyMatch(r -> vid.toString().equals(r.key())), Duration.ofSeconds(30));
            var rec = dlq.stream().filter(r -> vid.toString().equals(r.key())).findFirst().orElseThrow();
            assertThat(header(rec, "x-dlq-reason")).startsWith("RETRIES_EXHAUSTED");
            assertThat(consumer.attempts.get() - before).as("1 delivery + 3 retries").isGreaterThanOrEqualTo(4);
        }
    }
}
