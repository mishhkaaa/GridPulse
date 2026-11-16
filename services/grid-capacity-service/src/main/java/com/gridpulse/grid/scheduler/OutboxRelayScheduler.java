package com.gridpulse.grid.scheduler;

import com.gridpulse.grid.repository.OutboxEventRepository;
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

    public OutboxRelayScheduler(OutboxEventRepository outboxRepo,
                                 KafkaTemplate<String, String> kafkaTemplate,
                                 MeterRegistry meterRegistry) {
        this.outboxRepo = outboxRepo;
        this.kafkaTemplate = kafkaTemplate;

        Gauge.builder("gridpulse_outbox_pending", outboxRepo, OutboxEventRepository::countUnpublished)
                .description("Number of outbox events waiting to be published")
                .register(meterRegistry);
    }

    @Scheduled(fixedDelayString = "${gridpulse.grid.outbox.relay-interval-ms:200}")
    @Transactional
    public void relay() {
        var pending = outboxRepo.findUnpublishedForUpdate();
        if (pending.isEmpty()) return;

        for (var event : pending) {
            try {
                kafkaTemplate.send(event.getTopic(), event.getEventKey(), event.getPayload()).get();
                event.markPublished();
                outboxRepo.save(event);
            } catch (Exception e) {
                log.error("Failed to publish outbox event {} to topic {}: {}",
                        event.getEventId(), event.getTopic(), e.getMessage());
                break; // Stop batch on failure; retry next tick
            }
        }
    }
}
