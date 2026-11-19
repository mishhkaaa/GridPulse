package com.gridpulse.session.event;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gridpulse.session.domain.ChargingSession;
import com.gridpulse.session.domain.OutboxEvent;
import com.gridpulse.session.repository.OutboxEventRepository;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Writes session lifecycle events to the outbox in the caller's transaction.
 * Topic: gridpulse.session.events.v1, key: sessionId
 */
@Component
public class SessionEventPublisher {

    static final String TOPIC = "gridpulse.session.events.v1";
    static final String PRODUCER = "Charging Session Service";

    private final OutboxEventRepository outboxRepo;
    private final ObjectMapper objectMapper;

    public SessionEventPublisher(OutboxEventRepository outboxRepo, ObjectMapper objectMapper) {
        this.outboxRepo = outboxRepo;
        this.objectMapper = objectMapper;
    }

    public void publishChargingRequested(ChargingSession session, UUID correlationId) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("sessionId", session.getSessionId().toString());
        payload.put("vehicleId", session.getVehicleId().toString());
        payload.put("stationId", session.getStationId() != null ? session.getStationId().toString() : null);
        payload.put("initialSocPercent", session.getInitialSocPercent());
        payload.put("targetSocPercent", session.getTargetSocPercent());
        payload.put("departureAt", session.getDepartureAt().toString());
        payload.put("attempt", session.getAttempt());
        payload.put("requestedAt", session.getCreatedAt().toString());
        write("charging.requested", session.getSessionId(), correlationId, null, payload);
    }

    private static String id(java.util.UUID u) { return u != null ? u.toString() : null; }

    /** Fields shared by the terminal events (completed/failed/cancelled): nullable references per the contract. */
    private LinkedHashMap<String, Object> terminalBase(ChargingSession s) {
        var m = new LinkedHashMap<String, Object>();
        m.put("sessionId", s.getSessionId().toString());
        m.put("vehicleId", s.getVehicleId().toString());
        m.put("stationId", id(s.getStationId()));
        m.put("chargerId", id(s.getChargerId()));
        m.put("feederId", id(s.getFeederId()));
        m.put("reservationId", id(s.getReservationId()));
        return m;
    }

    private static String ts(Instant i) { return (i != null ? i : Instant.now()).toString(); }

    // Contract: docs/contracts/events/schemas/charging.*.v1.schema.json (additionalProperties=false: no extra fields).
    public void publishChargingStarted(ChargingSession session, UUID correlationId, UUID causationId) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("sessionId", session.getSessionId().toString());
        payload.put("vehicleId", session.getVehicleId().toString());
        payload.put("stationId", id(session.getStationId()));
        payload.put("chargerId", id(session.getChargerId()));
        payload.put("feederId", id(session.getFeederId()));
        payload.put("reservationId", id(session.getReservationId()));
        payload.put("allocatedPowerKw", session.getAllocatedPowerKw());
        payload.put("energyRequestedKwh", session.getEnergyRequestedKwh());   // required: Metering needs it to know the charging target
        payload.put("startedAt", ts(session.getStartedAt()));
        write("charging.started", session.getSessionId(), correlationId, causationId, payload);
    }

    private static final java.util.Set<String> PAUSE_REASONS = java.util.Set.of("STATION_OFFLINE", "CHARGER_FAULTED", "VEHICLE_REQUEST");

    public void publishChargingPaused(ChargingSession session, String reason, UUID correlationId, UUID causationId) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("sessionId", session.getSessionId().toString());
        payload.put("reason", PAUSE_REASONS.contains(reason) ? reason : "VEHICLE_REQUEST");
        payload.put("pausedAt", Instant.now().toString());
        payload.put("reservationRetained", session.getReservationId() != null);
        write("charging.paused", session.getSessionId(), correlationId, causationId, payload);
    }

    public void publishChargingResumed(ChargingSession session, UUID correlationId, UUID causationId) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("sessionId", session.getSessionId().toString());
        payload.put("allocatedPowerKw", session.getAllocatedPowerKw());
        payload.put("resumedAt", Instant.now().toString());
        write("charging.resumed", session.getSessionId(), correlationId, causationId, payload);
    }

    public void publishChargingCompleted(ChargingSession session, UUID correlationId, UUID causationId) {
        var payload = terminalBase(session);
        payload.put("deliveredEnergyKwh", session.getDeliveredEnergyKwh());
        payload.put("finalSocPercent", session.getCurrentSocPercent());
        payload.put("completedAt", ts(session.getEndedAt()));
        write("charging.completed", session.getSessionId(), correlationId, causationId, payload);
    }

    /**
     * Maps internal failure causes onto the APPROVED reason enum. DEADLINE_INFEASIBLE and other final allocation rejections have no enum value
     * of their own in contract v1, so they are reported as ALLOCATION_ATTEMPTS_EXHAUSTED (docs/progress/integration-sprint-1.md, contract proposal CP-1).
     */
    static String failureReason(String internal) {
        if (internal == null) return "INTERNAL";
        return switch (internal) {
            case "DEADLINE_PASSED", "DEPARTURE_PASSED" -> "DEADLINE_PASSED";
            case "PAUSE_TIMEOUT", "STATION_FAILURE", "INTERNAL" -> internal;
            default -> "ALLOCATION_ATTEMPTS_EXHAUSTED";
        };
    }

    private static final java.util.Set<String> CANCEL_REASONS = java.util.Set.of("USER_CANCELLED", "VEHICLE_DISCONNECTED", "OPERATOR", "RECONCILIATION");

    public void publishChargingFailed(ChargingSession session, String reason, String previousStatus, UUID correlationId, UUID causationId) {
        var payload = terminalBase(session);
        payload.put("reason", failureReason(reason));
        payload.put("previousStatus", previousStatus);
        payload.put("failedAt", ts(session.getEndedAt()));
        write("charging.failed", session.getSessionId(), correlationId, causationId, payload);
    }

    public void publishChargingCancelled(ChargingSession session, String reason, String previousStatus, UUID correlationId, UUID causationId) {
        var payload = terminalBase(session);
        payload.put("reason", CANCEL_REASONS.contains(reason) ? reason : "USER_CANCELLED");
        payload.put("previousStatus", previousStatus);
        payload.put("cancelledAt", ts(session.getEndedAt()));
        write("charging.cancelled", session.getSessionId(), correlationId, causationId, payload);
    }

    private void write(String eventType, UUID sessionId, UUID correlationId, UUID causationId, Object payloadObj) {
        try {
            var eventId = UUID.randomUUID();
            var envelope = new LinkedHashMap<String, Object>();
            envelope.put("eventId", eventId.toString());
            envelope.put("eventType", eventType);
            envelope.put("schemaVersion", 1);
            envelope.put("occurredAt", Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS).toString());
            envelope.put("producer", PRODUCER);
            envelope.put("aggregateType", "Session");
            envelope.put("aggregateId", sessionId.toString());
            // The session id is the workflow correlation id: one stable id for charging.requested -> allocation -> charging -> release (docs/contracts/event-catalog.md envelope)
            envelope.put("correlationId", sessionId.toString());
            envelope.put("causationId", causationId != null ? causationId.toString() : null);
            envelope.put("payload", payloadObj);
            var json = objectMapper.writeValueAsString(envelope);
            outboxRepo.save(new OutboxEvent(eventId, TOPIC, sessionId.toString(), eventType, json)
                    .withHeaders(outboxHeaders(String.valueOf(envelope.get("correlationId")))));
        } catch (Exception e) {
            throw new RuntimeException("Failed to write session outbox event: " + eventType, e);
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
