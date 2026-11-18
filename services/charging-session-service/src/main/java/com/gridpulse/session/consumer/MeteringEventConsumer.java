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
public class MeteringEventConsumer {

    private static final Logger log = LoggerFactory.getLogger(MeteringEventConsumer.class);
    private final SessionService sessionService;
    private final ObjectMapper objectMapper;

    public MeteringEventConsumer(SessionService sessionService, ObjectMapper objectMapper) {
        this.sessionService = sessionService;
        this.objectMapper = objectMapper;
    }

    @KafkaListener(
            topics = "gridpulse.metering.progress.v1",
            groupId = "charging-session-service",
            containerFactory = "kafkaListenerContainerFactory")
    public void onMeterProgress(ConsumerRecord<String, String> record, Acknowledgment ack) {
        try {
            var node = objectMapper.readTree(record.value());
            var eventId = UUID.fromString(node.path("eventId").asText());
            var correlationId = UUID.fromString(node.path("correlationId").asText());
            var causationId = node.path("causationId").isNull() ? null
                    : UUID.fromString(node.path("causationId").asText());
            var payload = node.path("payload");

            sessionService.handleMeterProgress(
                    eventId,
                    UUID.fromString(payload.path("sessionId").asText()),
                    new BigDecimal(payload.path("deliveredEnergyKwh").asText()),
                    new BigDecimal(payload.path("socPercent").asText()),
                    correlationId, causationId);

            ack.acknowledge();
        } catch (Exception e) {
            log.error("Error processing meter progress at offset {}: {}", record.offset(), e.getMessage(), e);
            throw new RuntimeException("Meter progress processing failed", e);
        }
    }
}
