package com.gridpulse.allocation.event;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gridpulse.allocation.domain.OutboxEvent;
import com.gridpulse.allocation.repository.OutboxEventRepository;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Writes allocation events to outbox in the caller's transaction.
 */
@Component
public class AllocationEventPublisher {

    static final String TOPIC = "gridpulse.allocation.events.v1";
    static final String PRODUCER = "Allocation Service";

    private final OutboxEventRepository outboxRepo;
    private final ObjectMapper objectMapper;

    public AllocationEventPublisher(OutboxEventRepository outboxRepo, ObjectMapper objectMapper) {
        this.outboxRepo = outboxRepo;
        this.objectMapper = objectMapper;
    }

    public void publishAllocationCreated(UUID sessionId, UUID allocationId, UUID vehicleId,
                                          UUID stationId, UUID chargerId, UUID feederId,
                                          UUID reservationId, BigDecimal grantedKw,
                                          BigDecimal energyKwh, Instant reservationExpiresAt,
                                          UUID correlationId, UUID causationId, int attempt) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("allocationId", allocationId.toString());
        payload.put("sessionId", sessionId.toString());
        payload.put("vehicleId", vehicleId.toString());
        payload.put("stationId", stationId.toString());
        payload.put("chargerId", chargerId.toString());
        payload.put("feederId", feederId.toString());
        payload.put("reservationId", reservationId.toString());
        payload.put("grantedPowerKw", grantedKw);
        payload.put("energyRequestedKwh", energyKwh);
        payload.put("reservationExpiresAt", reservationExpiresAt.toString());
        payload.put("algorithmVersion", "deadline-weighted-1");
        payload.put("attempt", attempt);
        writeOutbox("allocation.created", sessionId.toString(), sessionId, correlationId, causationId, payload);
    }

    public void publishAllocationRejected(UUID sessionId, int attempt, String reason,
                                           boolean retryable, UUID correlationId, UUID causationId) {
        var payload = Map.of(
                "sessionId", sessionId.toString(),
                "attempt", attempt,
                "reason", reason,
                "retryable", retryable
        );
        writeOutbox("allocation.rejected", sessionId.toString(), sessionId, correlationId, causationId, payload);
    }

    private void writeOutbox(String eventType, String key, UUID aggregateId,
                              UUID correlationId, UUID causationId, Object payloadObj) {
        try {
            var eventId = UUID.randomUUID();
            var envelope = new LinkedHashMap<String, Object>();
            envelope.put("eventId", eventId.toString());
            envelope.put("eventType", eventType);
            envelope.put("schemaVersion", 1);
            envelope.put("occurredAt", Instant.now().toString());
            envelope.put("producer", PRODUCER);
            envelope.put("aggregateType", "Session");
            envelope.put("aggregateId", aggregateId.toString());
            // The session id is the workflow correlation id: one stable id for charging.requested -> allocation -> charging -> release (docs/contracts/event-catalog.md envelope)
            envelope.put("correlationId", aggregateId.toString());
            envelope.put("causationId", causationId != null ? causationId.toString() : null);
            envelope.put("payload", payloadObj);
            var json = objectMapper.writeValueAsString(envelope);
            outboxRepo.save(new OutboxEvent(eventId, TOPIC, key, eventType, json)
                    .withHeaders(outboxHeaders(String.valueOf(envelope.get("correlationId")))));
        } catch (Exception e) {
            throw new RuntimeException("Failed to write outbox event: " + eventType, e);
        }
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private io.micrometer.tracing.Tracer tracer;

    /** Headers persisted with the outbox row: W3C traceparent of the CURRENT span (the relay publishes later, on another thread) and the correlation id. */
    private String outboxHeaders(String correlationId) {
        var sb = new StringBuilder("{\"x-correlation-id\":\"").append(correlationId).append('"');
        var span = tracer == null ? null : tracer.currentSpan();
        if (span != null) {
            var c = span.context();
            sb.append(",\"traceparent\":\"00-").append(c.traceId()).append('-').append(c.spanId()).append('-')
              .append(Boolean.FALSE.equals(c.sampled()) ? "00" : "01").append('"');
        }
        return sb.append('}').toString();
    }
}
