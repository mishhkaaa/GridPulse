package com.gridpulse.grid.event;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gridpulse.grid.domain.OutboxEvent;
import com.gridpulse.grid.domain.Reservation;
import com.gridpulse.grid.repository.OutboxEventRepository;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * Writes outbox events to the DB in the caller's transaction.
 * The relay task picks them up and publishes to Kafka.
 */
@Component
public class GridEventPublisher {

    static final String TOPIC = "gridpulse.grid.events.v1";
    static final String PRODUCER = "Grid Capacity Service";

    private final OutboxEventRepository outboxRepo;
    private final ObjectMapper objectMapper;

    public GridEventPublisher(OutboxEventRepository outboxRepo, ObjectMapper objectMapper) {
        this.outboxRepo = outboxRepo;
        this.objectMapper = objectMapper;
    }

    public void publishCapacityChanged(UUID feederId, long feederVersion,
                                       BigDecimal previousKw, BigDecimal newKw,
                                       BigDecimal committedKw, BigDecimal availableKw,
                                       String reason, boolean curtailmentApplied,
                                       UUID correlationId) {
        var payload = Map.of(
                "feederId", feederId.toString(),
                "feederVersion", feederVersion,
                "previousCapacityKw", previousKw,
                "newCapacityKw", newKw,
                "committedKw", committedKw,
                "availableKw", availableKw,
                "reason", reason,
                "curtailmentApplied", curtailmentApplied
        );
        writeOutbox("grid.capacity.changed", feederId.toString(), feederId, correlationId, null, payload);
    }

    public void publishReservationAdjusted(Reservation reservation, BigDecimal previousKw,
                                            UUID correlationId) {
        var payload = Map.of(
                "reservationId", reservation.getReservationId().toString(),
                "sessionId", reservation.getSessionId().toString(),
                "feederId", reservation.getFeederId().toString(),
                "previousKw", previousKw,
                "newKw", reservation.getGrantedKw(),
                "reason", "CAPACITY_CURTAILMENT"   // contract: grid.reservation.adjusted.v1 requires previousKw/newKw/reason
        );
        writeOutbox("grid.reservation.adjusted", reservation.getFeederId().toString(),
                reservation.getFeederId(), reservation.getSessionId(), null, payload);   // session id = workflow correlation id
    }

    public void publishReservationReleased(Reservation reservation, UUID correlationId) {
        var payload = Map.of(
                "reservationId", reservation.getReservationId().toString(),
                "sessionId", reservation.getSessionId().toString(),
                "feederId", reservation.getFeederId().toString(),
                "releasedKw", reservation.getGrantedKw(),
                "reason", reservation.getReleaseReason()
        );
        writeOutbox("grid.reservation.released", reservation.getFeederId().toString(),
                reservation.getFeederId(), reservation.getSessionId(), null, payload);   // session id = workflow correlation id
    }

    private void writeOutbox(String eventType, String key, UUID aggregateId,
                              UUID correlationId, UUID causationId, Object payloadObj) {
        try {
            var eventId = UUID.randomUUID();
            // LinkedHashMap, not Map.of: causationId is legitimately null and Map.of rejects null values (every outbox write used to throw NPE).
            var envelope = new java.util.LinkedHashMap<String, Object>();
            envelope.put("eventId", eventId.toString());
            envelope.put("eventType", eventType);
            envelope.put("schemaVersion", 1);
            envelope.put("occurredAt", Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS).toString());
            envelope.put("producer", PRODUCER);
            envelope.put("aggregateType", "Feeder");
            envelope.put("aggregateId", aggregateId.toString());
            envelope.put("correlationId", correlationId != null ? correlationId.toString() : UUID.randomUUID().toString());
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
