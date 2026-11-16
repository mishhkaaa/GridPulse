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

    public void publishChargingStarted(ChargingSession session, UUID correlationId, UUID causationId) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("sessionId", session.getSessionId().toString());
        payload.put("vehicleId", session.getVehicleId().toString());
        payload.put("stationId", session.getStationId() != null ? session.getStationId().toString() : null);
        payload.put("chargerId", session.getChargerId() != null ? session.getChargerId().toString() : null);
        payload.put("feederId", session.getFeederId() != null ? session.getFeederId().toString() : null);
        payload.put("reservationId", session.getReservationId() != null ? session.getReservationId().toString() : null);
        payload.put("allocatedPowerKw", session.getAllocatedPowerKw());
        payload.put("startedAt", session.getStartedAt() != null ? session.getStartedAt().toString() : Instant.now().toString());
        write("charging.started", session.getSessionId(), correlationId, causationId, payload);
    }

    public void publishChargingPaused(ChargingSession session, String reason, UUID correlationId, UUID causationId) {
        var payload = Map.of(
                "sessionId", session.getSessionId().toString(),
                "reason", reason != null ? reason : "UNKNOWN",
                "pausedAt", Instant.now().toString()
        );
        write("charging.paused", session.getSessionId(), correlationId, causationId, payload);
    }

    public void publishChargingResumed(ChargingSession session, UUID correlationId, UUID causationId) {
        var payload = Map.of(
                "sessionId", session.getSessionId().toString(),
                "resumedAt", Instant.now().toString()
        );
        write("charging.resumed", session.getSessionId(), correlationId, causationId, payload);
    }

    public void publishChargingCompleted(ChargingSession session, UUID correlationId, UUID causationId) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("sessionId", session.getSessionId().toString());
        payload.put("vehicleId", session.getVehicleId().toString());
        payload.put("reservationId", session.getReservationId() != null ? session.getReservationId().toString() : null);
        payload.put("deliveredEnergyKwh", session.getDeliveredEnergyKwh());
        payload.put("finalSocPercent", session.getCurrentSocPercent());
        payload.put("endedAt", session.getEndedAt() != null ? session.getEndedAt().toString() : Instant.now().toString());
        write("charging.completed", session.getSessionId(), correlationId, causationId, payload);
    }

    public void publishChargingFailed(ChargingSession session, String reason, UUID correlationId, UUID causationId) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("sessionId", session.getSessionId().toString());
        payload.put("vehicleId", session.getVehicleId().toString());
        payload.put("reservationId", session.getReservationId() != null ? session.getReservationId().toString() : null);
        payload.put("reason", reason != null ? reason : "UNKNOWN");
        payload.put("deliveredEnergyKwh", session.getDeliveredEnergyKwh());
        payload.put("endedAt", session.getEndedAt() != null ? session.getEndedAt().toString() : Instant.now().toString());
        write("charging.failed", session.getSessionId(), correlationId, causationId, payload);
    }

    public void publishChargingCancelled(ChargingSession session, String reason, UUID correlationId, UUID causationId) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("sessionId", session.getSessionId().toString());
        payload.put("vehicleId", session.getVehicleId().toString());
        payload.put("reservationId", session.getReservationId() != null ? session.getReservationId().toString() : null);
        payload.put("reason", reason != null ? reason : "USER_CANCELLED");
        payload.put("deliveredEnergyKwh", session.getDeliveredEnergyKwh());
        payload.put("endedAt", session.getEndedAt() != null ? session.getEndedAt().toString() : Instant.now().toString());
        write("charging.cancelled", session.getSessionId(), correlationId, causationId, payload);
    }

    private void write(String eventType, UUID sessionId, UUID correlationId, UUID causationId, Object payloadObj) {
        try {
            var eventId = UUID.randomUUID();
            var envelope = new LinkedHashMap<String, Object>();
            envelope.put("eventId", eventId.toString());
            envelope.put("eventType", eventType);
            envelope.put("schemaVersion", 1);
            envelope.put("occurredAt", Instant.now().toString());
            envelope.put("producer", PRODUCER);
            envelope.put("aggregateType", "Session");
            envelope.put("aggregateId", sessionId.toString());
            envelope.put("correlationId", correlationId != null ? correlationId.toString() : UUID.randomUUID().toString());
            envelope.put("causationId", causationId != null ? causationId.toString() : null);
            envelope.put("payload", payloadObj);
            var json = objectMapper.writeValueAsString(envelope);
            outboxRepo.save(new OutboxEvent(eventId, TOPIC, sessionId.toString(), eventType, json));
        } catch (Exception e) {
            throw new RuntimeException("Failed to write session outbox event: " + eventType, e);
        }
    }
}
