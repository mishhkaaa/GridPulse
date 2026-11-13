package com.gridpulse.platform.messaging;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;

/**
 * Polling outbox publisher (ADR-0007). Guarantees: at-least-once, and strict per-key order as long as rows are published in id order.
 * Order is protected by a transaction-level advisory lock: only one relay instance publishes at any moment, so a second
 * instance can never publish a later row of a key while the first is mid-batch. A crash after Kafka acknowledged but before
 * the row was marked republishes it (duplicate) - consumers dedupe by eventId.
 */
public class OutboxRelay {
    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);
    private static final long ADVISORY_LOCK_KEY = 727_001L;

    private final JdbcClient jdbc;
    private final KafkaTemplate<String, String> kafka;
    private final TransactionTemplate tx;
    private final EventCodec codec;
    private final OutboxProperties props;
    private final Counter published;
    private final Counter failures;

    public OutboxRelay(JdbcClient jdbc, KafkaTemplate<String, String> kafka, TransactionTemplate tx, EventCodec codec,
                       OutboxProperties props, MeterRegistry registry) {
        this.jdbc = jdbc;
        this.kafka = kafka;
        this.tx = tx;
        this.codec = codec;
        this.props = props;
        this.published = Counter.builder("gridpulse_outbox_published_total").register(registry);
        this.failures = Counter.builder("gridpulse_outbox_publish_failures_total").register(registry);
        Gauge.builder("gridpulse_outbox_pending", this, OutboxRelay::pendingSafe).register(registry);
        Gauge.builder("gridpulse_outbox_oldest_age_seconds", this, OutboxRelay::oldestAgeSafe).register(registry);
    }

    private record Row(long id, String eventId, String topic, String key, String type, String payload, String headers) {}

    @Scheduled(fixedDelayString = "${gridpulse.outbox.poll-ms:200}")
    public void tick() {
        try {
            int n;
            do {
                n = publishBatch();
            } while (n >= props.batchSize());
        } catch (Exception e) {
            // DB or Kafka unavailable: backlog simply grows, nothing is lost; next tick retries.
            log.warn("outbox relay tick failed: {}", e.toString());
        }
    }

    /** Publishes one batch in a single transaction; returns the number of rows published. Public for tests. */
    public int publishBatch() {
        Integer n = tx.execute(status -> {
            Boolean locked = jdbc.sql("SELECT pg_try_advisory_xact_lock(:k)").param("k", ADVISORY_LOCK_KEY).query(Boolean.class).single();
            if (!Boolean.TRUE.equals(locked)) return 0;
            List<Row> rows = jdbc.sql("""
                    SELECT id, event_id::text AS event_id, topic, event_key, event_type, payload::text AS payload, headers::text AS headers
                    FROM outbox_events WHERE published_at IS NULL ORDER BY id LIMIT :n
                    """)
                    .param("n", props.batchSize())
                    .query((rs, i) -> new Row(rs.getLong("id"), rs.getString("event_id"), rs.getString("topic"), rs.getString("event_key"),
                            rs.getString("event_type"), rs.getString("payload"), rs.getString("headers")))
                    .list();
            int ok = 0;
            for (Row r : rows) {
                try {
                    kafka.send(record(r)).get(props.sendTimeoutMs(), TimeUnit.MILLISECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    failures.increment();
                    break;
                } catch (Exception e) {
                    // Stop at the first failure so later rows of the same key are never published before this one.
                    failures.increment();
                    log.warn("outbox publish failed for event {} ({}): {} <- root cause: {}", r.eventId(), r.type(), e.toString(), rootCause(e));
                    break;
                }
                jdbc.sql("UPDATE outbox_events SET published_at = :t WHERE id = :id")
                        .param("t", Timestamp.from(Instant.now())).param("id", r.id()).update();
                published.increment();
                ok++;
            }
            return ok;
        });
        return n == null ? 0 : n;
    }

    private static String rootCause(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && t.getCause() != t) t = t.getCause();
        return t.getClass().getName() + ": " + t.getMessage();
    }

    private ProducerRecord<String, String> record(Row r) {
        ProducerRecord<String, String> pr = new ProducerRecord<>(r.topic(), r.key(), r.payload());
        Map<String, String> h = codec.mapper().readValue(r.headers(), new TypeReference<Map<String, String>>() {});
        h.forEach((k, v) -> pr.headers().add(new RecordHeader(k, v.getBytes(StandardCharsets.UTF_8))));
        pr.headers().add(new RecordHeader("x-event-id", r.eventId().getBytes(StandardCharsets.UTF_8)));
        pr.headers().add(new RecordHeader("x-event-type", r.type().getBytes(StandardCharsets.UTF_8)));
        return pr;
    }

    private double pendingSafe() {
        try {
            return jdbc.sql("SELECT count(*) FROM outbox_events WHERE published_at IS NULL").query(Long.class).single();
        } catch (Exception e) {
            return Double.NaN;
        }
    }

    private double oldestAgeSafe() {
        try {
            Double v = jdbc.sql("SELECT COALESCE(EXTRACT(EPOCH FROM (now() - min(created_at))), 0) FROM outbox_events WHERE published_at IS NULL")
                    .query(Double.class).single();
            return v == null ? 0 : v;
        } catch (Exception e) {
            return Double.NaN;
        }
    }
}
