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
import java.time.Instant;
import java.util.UUID;

@Component
public class AllocationEventConsumer {

    private static final Logger log = LoggerFactory.getLogger(AllocationEventConsumer.class);
    private final SessionService sessionService;
    private final ObjectMapper objectMapper;

    public AllocationEventConsumer(SessionService sessionService, ObjectMapper objectMapper) {
        this.sessionService = sessionService;
        this.objectMapper = objectMapper;
    }

    @KafkaListener(
            topics = "gridpulse.allocation.events.v1",
            groupId = "charging-session-service",
            containerFactory = "kafkaListenerContainerFactory")
    public void onAllocationEvent(ConsumerRecord<String, String> record, Acknowledgment ack) {
        try {
            var node = objectMapper.readTree(record.value());
            var eventId = UUID.fromString(node.path("eventId").asText());
            var eventType = node.path("eventType").asText();
            var correlationId = UUID.fromString(node.path("correlationId").asText());
            var causationId = node.path("causationId").isNull() ? null
                    : UUID.fromString(node.path("causationId").asText());
            var payload = node.path("payload");

            switch (eventType) {
                case "allocation.created" -> {
                    sessionService.handleAllocationCreated(
                            eventId,
                            UUID.fromString(payload.path("sessionId").asText()),
                            payload.path("attempt") != null
                                    ? payload.path("attempt").asInt(1) : 1,
                            UUID.fromString(payload.path("stationId").asText()),
                            UUID.fromString(payload.path("chargerId").asText()),
                            UUID.fromString(payload.path("feederId").asText()),
                            UUID.fromString(payload.path("reservationId").asText()),
                            new BigDecimal(payload.path("grantedPowerKw").asText()),
                            new BigDecimal(payload.path("energyRequestedKwh").asText()),
                            Instant.parse(payload.path("reservationExpiresAt").asText()),
                            correlationId, causationId);
                }
                case "allocation.rejected" -> {
                    sessionService.handleAllocationRejected(
                            eventId,
                            UUID.fromString(payload.path("sessionId").asText()),
                            payload.path("attempt").asInt(1),
                            payload.path("reason").asText(),
                            payload.path("retryable").asBoolean(),
                            correlationId, causationId);
                }
                default -> { /* ignore */ }
            }
            ack.acknowledge();
        } catch (Exception e) {
            log.error("Error processing allocation event at offset {}: {}", record.offset(), e.getMessage(), e);
            throw new RuntimeException("Allocation event processing failed", e);
        }
    }
}
