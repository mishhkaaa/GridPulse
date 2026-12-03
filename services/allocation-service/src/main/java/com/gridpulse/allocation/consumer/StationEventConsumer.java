package com.gridpulse.allocation.consumer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gridpulse.allocation.domain.ChargerProfile;
import com.gridpulse.allocation.domain.ProcessedEvent;
import com.gridpulse.allocation.repository.ChargerProfileRepository;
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

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Maintains charger read model from station and charger events.
 * Also triggers queue re-evaluation on station.online and charger.recovered.
 */
@Component
public class StationEventConsumer {

    private static final Logger log = LoggerFactory.getLogger(StationEventConsumer.class);

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private io.micrometer.core.instrument.MeterRegistry dupMeters;
    private static final String CONSUMER = "allocation-service-station";

    private final ChargerProfileRepository chargerRepo;
    private final ProcessedEventRepository processedEventRepo;
    private final AllocationService allocationService;
    private final ObjectMapper objectMapper;
    private final Counter ignoredCounter;

    public StationEventConsumer(ChargerProfileRepository chargerRepo,
                                 ProcessedEventRepository processedEventRepo,
                                 AllocationService allocationService,
                                 ObjectMapper objectMapper,
                                 MeterRegistry meterRegistry) {
        this.chargerRepo = chargerRepo;
        this.processedEventRepo = processedEventRepo;
        this.allocationService = allocationService;
        this.objectMapper = objectMapper;
        this.ignoredCounter = Counter.builder("gridpulse_events_ignored_total")
                .tag("reason", "stale").tag("consumer", CONSUMER)
                .register(meterRegistry);
    }

    @KafkaListener(
            topics = "gridpulse.station.events.v1",
            groupId = "allocation-service",
            containerFactory = "kafkaListenerContainerFactory")
    @Transactional
    public void onStationEvent(ConsumerRecord<String, String> record, Acknowledgment ack) {
        try {
            var node = objectMapper.readTree(record.value());
            var eventId = UUID.fromString(node.path("eventId").asText());
            var eventType = node.path("eventType").asText();

            if (processedEventRepo.existsByIdConsumerAndIdEventId(CONSUMER, eventId)) {
                if (dupMeters != null) dupMeters.counter("gridpulse_events_duplicate_total", "consumer", CONSUMER).increment();
                ignoredCounter.increment();
                ack.acknowledge();
                return;
            }

            var payload = node.path("payload");
            switch (eventType) {
                case "station.registered" -> handleStationRegistered(payload);
                case "station.offline"    -> markStationChargers(payload.path("stationId").asText(), "OFFLINE");
                case "station.online"     -> {
                    markStationChargers(payload.path("stationId").asText(), "AVAILABLE");
                    allocationService.reEvaluateQueue("station.online");
                }
                case "charger.faulted"    -> {
                    var chargerId = UUID.fromString(payload.path("chargerId").asText());
                    updateChargerStatus(chargerId, "FAULTED");
                }
                case "charger.recovered"  -> {
                    var chargerId = UUID.fromString(payload.path("chargerId").asText());
                    updateChargerStatus(chargerId, "AVAILABLE");
                    allocationService.reEvaluateQueue("charger.recovered");
                }
                default -> { /* ignore */ }
            }

            processedEventRepo.save(new ProcessedEvent(CONSUMER, eventId));
            ack.acknowledge();

        } catch (Exception e) {
            log.error("Error processing station event: {}", e.getMessage(), e);
            throw new RuntimeException("Station event processing failed", e);
        }
    }

    private void handleStationRegistered(JsonNode payload) {
        var stationId = UUID.fromString(payload.path("stationId").asText());
        var feederId  = UUID.fromString(payload.path("feederId").asText());
        var chargersNode = payload.path("chargers");
        if (chargersNode.isArray()) {
            for (var c : chargersNode) {
                var chargerId  = UUID.fromString(c.path("chargerId").asText());
                var maxKw      = new BigDecimal(c.path("maxPowerKw").asText());
                var connector  = c.path("connectorType").asText();
                chargerRepo.findById(chargerId).ifPresentOrElse(
                        existing -> { /* idempotent */ },
                        () -> chargerRepo.save(ChargerProfile.create(chargerId, stationId, feederId, maxKw, connector))
                );
            }
        }
        log.debug("Station {} registered with {} chargers", stationId,
                chargersNode.isArray() ? chargersNode.size() : 0);
    }

    private void markStationChargers(String stationIdStr, String status) {
        var stationId = UUID.fromString(stationIdStr);
        chargerRepo.findByStationId(stationId).forEach(c -> {
            c.setStatus(status);
            chargerRepo.save(c);
        });
        log.debug("Marked {} chargers at station {} as {}", stationId, stationId, status);
    }

    private void updateChargerStatus(UUID chargerId, String status) {
        chargerRepo.findById(chargerId).ifPresent(c -> {
            c.setStatus(status);
            chargerRepo.save(c);
        });
    }
}
