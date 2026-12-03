package com.gridpulse.allocation.consumer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gridpulse.allocation.domain.ProcessedEvent;
import com.gridpulse.allocation.repository.ProcessedEventRepository;
import com.gridpulse.allocation.service.AllocationService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/**
 * Consumes grid.capacity.changed and grid.reservation.released.
 * Both trigger queue re-evaluation (capacity may have freed up).
 */
@Component
public class GridEventConsumer {

    private static final Logger log = LoggerFactory.getLogger(GridEventConsumer.class);

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private io.micrometer.core.instrument.MeterRegistry dupMeters;
    private static final String CONSUMER = "allocation-service-grid";

    private final ProcessedEventRepository processedEventRepo;
    private final AllocationService allocationService;
    private final ObjectMapper objectMapper;
    private final Counter ignoredCounter;

    public GridEventConsumer(ProcessedEventRepository processedEventRepo,
                              AllocationService allocationService,
                              ObjectMapper objectMapper,
                              MeterRegistry meterRegistry) {
        this.processedEventRepo = processedEventRepo;
        this.allocationService = allocationService;
        this.objectMapper = objectMapper;
        this.ignoredCounter = Counter.builder("gridpulse_events_ignored_total")
                .tag("reason", "stale").tag("consumer", CONSUMER)
                .register(meterRegistry);
    }

    @KafkaListener(
            topics = "gridpulse.grid.events.v1",
            groupId = "allocation-service",
            containerFactory = "kafkaListenerContainerFactory")
    @Transactional
    public void onGridEvent(ConsumerRecord<String, String> record, Acknowledgment ack) {
        try {
            var node = objectMapper.readTree(record.value());
            var eventId   = UUID.fromString(node.path("eventId").asText());
            var eventType = node.path("eventType").asText();

            if (processedEventRepo.existsByIdConsumerAndIdEventId(CONSUMER, eventId)) {
                if (dupMeters != null) dupMeters.counter("gridpulse_events_duplicate_total", "consumer", CONSUMER).increment();
                ignoredCounter.increment();
                ack.acknowledge();
                return;
            }

            switch (eventType) {
                case "grid.capacity.changed" -> {
                    // Capacity increase: re-evaluate queue; decrease: curtailment already handled by Grid
                    var payload = node.path("payload");
                    var newKw = payload.path("newCapacityKw").asDouble();
                    var prevKw = payload.path("previousCapacityKw").asDouble();
                    if (newKw >= prevKw) {
                        allocationService.reEvaluateQueue("grid.capacity.changed");
                    }
                    // On decrease, Allocation just waits; sessions will re-request via REVOKED_CAPACITY path
                }
                case "grid.reservation.released" -> {
                    var payload = node.path("payload");
                    var reason = payload.path("reason").asText();
                    if ("EXPIRED".equals(reason) || "REVOKED_CAPACITY".equals(reason)) {
                        // Capacity freed: re-evaluate queue
                        allocationService.reEvaluateQueue("grid.reservation.released." + reason);
                    }
                }
                default -> { /* grid.reservation.adjusted not relevant to Allocation */ }
            }

            processedEventRepo.save(new ProcessedEvent(CONSUMER, eventId));
            ack.acknowledge();

        } catch (Exception e) {
            log.error("Error processing grid event: {}", e.getMessage(), e);
            throw new RuntimeException("Grid event processing failed", e);
        }
    }
}
