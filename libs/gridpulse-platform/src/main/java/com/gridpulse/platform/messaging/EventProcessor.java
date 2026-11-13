package com.gridpulse.platform.messaging;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Idempotent event handling (INV-8, ADR-0006): parse -> dedupe on (consumer,eventId) -> apply effect, all in ONE transaction,
 * so "processed" is recorded if and only if the effect committed. Offsets are committed by the listener container afterwards
 * (at-least-once), so a crash between commit and offset commit simply redelivers and is deduplicated here.
 */
public class EventProcessor {
    private static final Logger log = LoggerFactory.getLogger(EventProcessor.class);

    private final EventCodec codec;
    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final MeterRegistry registry;
    private final Counter duplicates;

    public EventProcessor(EventCodec codec, JdbcClient jdbc, TransactionTemplate tx, MeterRegistry registry) {
        this.codec = codec;
        this.jdbc = jdbc;
        this.tx = tx;
        this.registry = registry;
        this.duplicates = Counter.builder("gridpulse_events_duplicate_total").register(registry);
    }

    public EventCodec codec() { return codec; }

    /** @return true if the event was applied, false if it was a duplicate. Parse/contract errors throw NonRetryableEventException. */
    public boolean process(String consumerName, String rawJson, Consumer<EventEnvelope> handler) {
        EventEnvelope env = codec.parse(rawJson);
        return process(consumerName, env, handler);
    }

    public boolean process(String consumerName, EventEnvelope env, Consumer<EventEnvelope> handler) {
        if (env.correlationId() != null) MDC.put(EventCodec.MDC_CORRELATION_ID, env.correlationId().toString());
        try {
            Boolean applied = tx.execute(status -> {
                if (!firstTime(consumerName, env.eventId())) return false;
                handler.accept(env);
                return true;
            });
            if (Boolean.TRUE.equals(applied)) {
                Timer.builder("gridpulse_event_processing_seconds").tag("eventType", env.eventType())
                        .publishPercentileHistogram().register(registry)
                        .record(Duration.between(env.occurredAt(), Instant.now()).abs());
                return true;
            }
            duplicates.increment();
            log.debug("duplicate event {} ({}) ignored by {}", env.eventId(), env.eventType(), consumerName);
            return false;
        } finally {
            MDC.remove(EventCodec.MDC_CORRELATION_ID);
        }
    }

    private boolean firstTime(String consumer, UUID eventId) {
        return jdbc.sql("""
                INSERT INTO processed_events(consumer, event_id, processed_at) VALUES (:c, :e, now())
                ON CONFLICT DO NOTHING
                """).param("c", consumer).param("e", eventId).update() == 1;
    }
}
