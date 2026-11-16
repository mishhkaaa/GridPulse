package com.gridpulse.allocation.consumer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gridpulse.allocation.service.AllocationService;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * Consumes charging.requested from gridpulse.session.events.v1.
 * Triggers the allocation flow for each new or re-requested session.
 */
@Component
public class ChargingRequestedConsumer {

    private static final Logger log = LoggerFactory.getLogger(ChargingRequestedConsumer.class);

    private final AllocationService allocationService;
    private final ObjectMapper objectMapper;

    public ChargingRequestedConsumer(AllocationService allocationService, ObjectMapper objectMapper) {
        this.allocationService = allocationService;
        this.objectMapper = objectMapper;
    }

    @KafkaListener(
            topics = "gridpulse.session.events.v1",
            groupId = "allocation-service",
            containerFactory = "kafkaListenerContainerFactory")
    public void onSessionEvent(ConsumerRecord<String, String> record, Acknowledgment ack) {
        try {
            var node = objectMapper.readTree(record.value());
            var eventType = node.path("eventType").asText();

            switch (eventType) {
                case "charging.requested" -> handleChargingRequested(node);
                case "charging.completed", "charging.failed", "charging.cancelled" -> {
                    var eventId = UUID.fromString(node.path("eventId").asText());
                    var sessionId = UUID.fromString(node.path("payload").path("sessionId").asText());
                    allocationService.handleSessionTerminal(eventId, sessionId);
                }
                default -> { /* ignore other session events */ }
            }
            ack.acknowledge();

        } catch (Exception e) {
            log.error("Error processing session event at offset {}: {}", record.offset(), e.getMessage(), e);
            throw new RuntimeException("Event processing failed", e);
        }
    }

    private void handleChargingRequested(com.fasterxml.jackson.databind.JsonNode node) {
        var eventId = UUID.fromString(node.path("eventId").asText());
        var correlationId = UUID.fromString(node.path("correlationId").asText());
        var payload = node.path("payload");

        var sessionId  = UUID.fromString(payload.path("sessionId").asText());
        var vehicleId  = UUID.fromString(payload.path("vehicleId").asText());
        var stationId  = payload.path("stationId").isNull() ? null
                : UUID.fromString(payload.path("stationId").asText());
        var initialSoc = new BigDecimal(payload.path("initialSocPercent").asText());
        var targetSoc  = new BigDecimal(payload.path("targetSocPercent").asText());
        var departureAt = Instant.parse(payload.path("departureAt").asText());
        var attempt    = payload.path("attempt").asInt(1);

        log.debug("Received charging.requested session={} attempt={}", sessionId, attempt);
        allocationService.handleChargingRequested(eventId, sessionId, vehicleId, stationId,
                initialSoc, targetSoc, departureAt, attempt, correlationId);
    }
}
