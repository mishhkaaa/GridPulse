package com.gridpulse.platform.messaging;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import java.sql.Timestamp;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Transactional outbox writer (ADR-0007). MUST be called inside the same transaction as the business state change:
 * {@code Propagation.MANDATORY} makes a call outside a transaction fail loudly instead of silently re-introducing the dual-write problem.
 * The table DDL is in the library README; each service owns its own copy of the table in its own database.
 */
public class OutboxWriter {
    private final JdbcClient jdbc;
    private final EventCodec codec;
    private final ObjectProvider<Tracer> tracer;

    public OutboxWriter(JdbcClient jdbc, EventCodec codec, ObjectProvider<Tracer> tracer) {
        this.jdbc = jdbc;
        this.codec = codec;
        this.tracer = tracer;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void write(String topic, String key, EventEnvelope event) {
        Map<String, String> headers = new LinkedHashMap<>();
        String tp = currentTraceparent();
        if (tp != null) headers.put("traceparent", tp);
        if (event.correlationId() != null) headers.put("x-correlation-id", event.correlationId().toString());
        else if (MDC.get(EventCodec.MDC_CORRELATION_ID) != null) headers.put("x-correlation-id", MDC.get(EventCodec.MDC_CORRELATION_ID));
        jdbc.sql("""
                INSERT INTO outbox_events(event_id, topic, event_key, event_type, payload, headers, created_at)
                VALUES (:eventId, :topic, :key, :type, CAST(:payload AS jsonb), CAST(:headers AS jsonb), :createdAt)
                """)
                .param("eventId", event.eventId())
                .param("topic", topic)
                .param("key", key)
                .param("type", event.eventType())
                .param("payload", codec.toJson(event))
                .param("headers", codec.mapper().writeValueAsString(headers))
                .param("createdAt", Timestamp.from(java.time.Instant.now()))
                .update();
    }

    private String currentTraceparent() {
        Tracer t = tracer.getIfAvailable();
        if (t == null) return null;
        Span span = t.currentSpan();
        if (span == null) return null;
        var ctx = span.context();
        return "00-" + ctx.traceId() + "-" + ctx.spanId() + "-" + (Boolean.FALSE.equals(ctx.sampled()) ? "00" : "01");
    }
}
