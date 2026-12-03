package com.gridpulse.grid.scheduler;

import com.gridpulse.grid.repository.OutboxEventRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Polling outbox relay — reads unpublished outbox rows and publishes to Kafka.
 * Uses SKIP LOCKED so multiple instances are safe.
 * On Kafka ack success marks published_at. On failure stops the batch for that key.
 * Doc: docs/architecture/05-consistency-and-transactions.md §6
 */
@Component
public class OutboxRelayScheduler {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelayScheduler.class);

    private final OutboxEventRepository outboxRepo;
    private final KafkaTemplate<String, String> kafkaTemplate;
    private final Counter published;
    private final Counter failures;

    public OutboxRelayScheduler(OutboxEventRepository outboxRepo,
                                 KafkaTemplate<String, String> kafkaTemplate,
                                 MeterRegistry meterRegistry) {
        this.outboxRepo = outboxRepo;
        this.kafkaTemplate = kafkaTemplate;

        Gauge.builder("gridpulse_outbox_pending", outboxRepo, OutboxEventRepository::countUnpublished)
                .description("Number of outbox events waiting to be published")
                .register(meterRegistry);
        this.published = Counter.builder("gridpulse_outbox_published_total").register(meterRegistry);
        this.failures = Counter.builder("gridpulse_outbox_publish_failures_total").register(meterRegistry);
    }

    @Scheduled(fixedDelayString = "${gridpulse.grid.outbox.relay-interval-ms:200}")
    @Transactional
    public void relay() {
        var pending = outboxRepo.findUnpublishedForUpdate();
        if (pending.isEmpty()) return;

        for (var event : pending) {
            try {
                kafkaTemplate.send(toRecord(event)).get();
                event.markPublished();
                published.increment();
                outboxRepo.save(event);
            } catch (Exception e) {
                failures.increment();
                log.error("Failed to publish outbox event {} to topic {}: {}",
                        event.getEventId(), event.getTopic(), e.getMessage());
                break; // Stop batch on failure; retry next tick
            }
        }
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper HEADER_MAPPER = new com.fasterxml.jackson.databind.ObjectMapper();

    /** Kafka record with the headers of docs/contracts/event-catalog.md: traceparent, x-correlation-id (stored with the row), x-event-id, x-event-type. */
    private static org.apache.kafka.clients.producer.ProducerRecord<String, String> toRecord(com.gridpulse.grid.domain.OutboxEvent event) {
        var pr = new org.apache.kafka.clients.producer.ProducerRecord<String, String>(event.getTopic(), event.getEventKey(), event.getPayload());
        try {
            HEADER_MAPPER.readTree(event.getHeaders()).fields().forEachRemaining(e ->
                    pr.headers().add(e.getKey(), e.getValue().asText().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (Exception ignored) {
            // malformed stored headers must never block publication
        }
        pr.headers().add("x-event-id", event.getEventId().toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        pr.headers().add("x-event-type", event.getEventType().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return pr;
    }
}
