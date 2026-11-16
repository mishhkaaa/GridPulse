package com.gridpulse.grid.consumer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gridpulse.grid.service.GridCapacityService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.UUID;

/**
 * Consumes terminal session events (charging.completed, charging.failed, charging.cancelled)
 * from gridpulse.session.events.v1 and releases the associated reservation.
 * Doc: docs/architecture/03-communication-patterns.md §2.2
 */
@Component
public class SessionEventConsumer {

    private static final Logger log = LoggerFactory.getLogger(SessionEventConsumer.class);
    private static final Set<String> TERMINAL_EVENT_TYPES =
            Set.of("charging.completed", "charging.failed", "charging.cancelled");

    private final GridCapacityService gridService;
    private final ObjectMapper objectMapper;
    private final Counter ignoredCounter;
    private final Counter duplicateCounter;

    public SessionEventConsumer(GridCapacityService gridService,
                                 ObjectMapper objectMapper,
                                 MeterRegistry meterRegistry) {
        this.gridService = gridService;
        this.objectMapper = objectMapper;
        this.ignoredCounter = Counter.builder("gridpulse_events_ignored_total")
                .tag("reason", "stale").tag("consumer", "grid-capacity-service")
                .register(meterRegistry);
        this.duplicateCounter = Counter.builder("gridpulse_events_duplicate_total")
                .tag("consumer", "grid-capacity-service")
                .register(meterRegistry);
    }

    @KafkaListener(
            topics = "gridpulse.session.events.v1",
            groupId = "grid-capacity-service",
            containerFactory = "kafkaListenerContainerFactory")
    public void onSessionEvent(ConsumerRecord<String, String> record, Acknowledgment ack) {
        try {
            var node = objectMapper.readTree(record.value());
            var eventType = node.path("eventType").asText();

            if (!TERMINAL_EVENT_TYPES.contains(eventType)) {
                // Not a terminal event we care about; ignore and ack
                ack.acknowledge();
                return;
            }

            var eventId = UUID.fromString(node.path("eventId").asText());
            var payload = node.path("payload");
            var sessionId = UUID.fromString(payload.path("sessionId").asText());

            log.debug("Processing {} for session {}", eventType, sessionId);
            gridService.handleSessionTerminalEvent(eventId, sessionId, "SESSION_ENDED");
            ack.acknowledge();

        } catch (Exception e) {
            log.error("Error processing session event at offset {}: {}", record.offset(), e.getMessage(), e);
            // Don't ack — will be retried by Spring Kafka retry mechanism
            throw new RuntimeException("Event processing failed", e);
        }
    }
}
