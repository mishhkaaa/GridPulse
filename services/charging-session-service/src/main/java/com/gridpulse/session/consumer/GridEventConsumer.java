package com.gridpulse.session.consumer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gridpulse.session.service.SessionService;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.UUID;

@Component
public class GridEventConsumer {

    private static final Logger log = LoggerFactory.getLogger(GridEventConsumer.class);
    private final SessionService sessionService;
    private final ObjectMapper objectMapper;

    public GridEventConsumer(SessionService sessionService, ObjectMapper objectMapper) {
        this.sessionService = sessionService;
        this.objectMapper = objectMapper;
    }

    @KafkaListener(
            topics = "gridpulse.grid.events.v1",
            groupId = "charging-session-service",
            containerFactory = "kafkaListenerContainerFactory")
    public void onGridEvent(ConsumerRecord<String, String> record, Acknowledgment ack) {
        try {
            var node = objectMapper.readTree(record.value());
            var eventId = UUID.fromString(node.path("eventId").asText());
            var eventType = node.path("eventType").asText();
            var correlationId = UUID.fromString(node.path("correlationId").asText());
            var causationId = node.path("causationId").isNull() ? null
                    : UUID.fromString(node.path("causationId").asText());
            var payload = node.path("payload");

            switch (eventType) {
                case "grid.reservation.released" -> {
                    sessionService.handleReservationReleased(
                            eventId,
                            UUID.fromString(payload.path("reservationId").asText()),
                            UUID.fromString(payload.path("sessionId").asText()),
                            payload.path("reason").asText(),
                            correlationId, causationId);
                }
                // contract: grid.reservation.adjusted.v1 payload = {reservationId, sessionId, feederId, previousKw, newKw, reason}
                case "grid.reservation.adjusted" -> {
                    sessionService.handleReservationAdjusted(
                            eventId,
                            UUID.fromString(payload.path("reservationId").asText()),
                            UUID.fromString(payload.path("sessionId").asText()),
                            new BigDecimal(payload.path("newKw").asText()),
                            correlationId);
                }
                default -> { /* grid.capacity.changed not relevant to Session */ }
            }
            ack.acknowledge();
        } catch (Exception e) {
            log.error("Error processing grid event at offset {}: {}", record.offset(), e.getMessage(), e);
            throw new RuntimeException("Grid event processing failed", e);
        }
    }
}
