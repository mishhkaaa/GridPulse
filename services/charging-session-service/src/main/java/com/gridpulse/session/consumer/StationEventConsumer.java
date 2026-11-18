package com.gridpulse.session.consumer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gridpulse.session.service.SessionService;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

import java.util.UUID;

@Component
public class StationEventConsumer {

    private static final Logger log = LoggerFactory.getLogger(StationEventConsumer.class);
    private final SessionService sessionService;
    private final ObjectMapper objectMapper;

    public StationEventConsumer(SessionService sessionService, ObjectMapper objectMapper) {
        this.sessionService = sessionService;
        this.objectMapper = objectMapper;
    }

    @KafkaListener(
            topics = "gridpulse.station.events.v1",
            groupId = "charging-session-service",
            containerFactory = "kafkaListenerContainerFactory")
    public void onStationEvent(ConsumerRecord<String, String> record, Acknowledgment ack) {
        try {
            var node = objectMapper.readTree(record.value());
            var eventId = UUID.fromString(node.path("eventId").asText());
            var eventType = node.path("eventType").asText();
            var correlationId = UUID.fromString(node.path("correlationId").asText());
            var payload = node.path("payload");

            switch (eventType) {
                case "station.offline" ->
                    sessionService.handleStationOffline(eventId,
                            UUID.fromString(payload.path("stationId").asText()), correlationId);
                case "station.online" ->
                    sessionService.handleStationOnline(eventId,
                            UUID.fromString(payload.path("stationId").asText()), correlationId);
                case "charger.faulted" ->
                    sessionService.handleChargerFaulted(eventId,
                            UUID.fromString(payload.path("chargerId").asText()), correlationId);
                case "charger.recovered" ->
                    sessionService.handleChargerRecovered(eventId,
                            UUID.fromString(payload.path("chargerId").asText()), correlationId);
                default -> { /* station.registered etc. not relevant */ }
            }
            ack.acknowledge();
        } catch (Exception e) {
            log.error("Error processing station event at offset {}: {}", record.offset(), e.getMessage(), e);
            throw new RuntimeException("Station event processing failed", e);
        }
    }
}
