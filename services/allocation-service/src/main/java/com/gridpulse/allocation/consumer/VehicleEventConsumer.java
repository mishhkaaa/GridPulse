package com.gridpulse.allocation.consumer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gridpulse.allocation.domain.ProcessedEvent;
import com.gridpulse.allocation.domain.VehicleProfile;
import com.gridpulse.allocation.repository.ProcessedEventRepository;
import com.gridpulse.allocation.repository.VehicleProfileRepository;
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
 * Maintains the vehicle read model from vehicle.registered / vehicle.updated events.
 */
@Component
public class VehicleEventConsumer {

    private static final Logger log = LoggerFactory.getLogger(VehicleEventConsumer.class);

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private io.micrometer.core.instrument.MeterRegistry dupMeters;
    private static final String CONSUMER = "allocation-service-vehicle";

    private final VehicleProfileRepository vehicleRepo;
    private final ProcessedEventRepository processedEventRepo;
    private final ObjectMapper objectMapper;

    public VehicleEventConsumer(VehicleProfileRepository vehicleRepo,
                                 ProcessedEventRepository processedEventRepo,
                                 ObjectMapper objectMapper) {
        this.vehicleRepo = vehicleRepo;
        this.processedEventRepo = processedEventRepo;
        this.objectMapper = objectMapper;
    }

    @KafkaListener(
            topics = "gridpulse.vehicle.events.v1",
            groupId = "allocation-service",
            containerFactory = "kafkaListenerContainerFactory")
    @Transactional
    public void onVehicleEvent(ConsumerRecord<String, String> record, Acknowledgment ack) {
        try {
            var node = objectMapper.readTree(record.value());
            var eventId = UUID.fromString(node.path("eventId").asText());
            var eventType = node.path("eventType").asText();

            if (processedEventRepo.existsByIdConsumerAndIdEventId(CONSUMER, eventId)) {
                if (dupMeters != null) dupMeters.counter("gridpulse_events_duplicate_total", "consumer", CONSUMER).increment();
                ack.acknowledge();
                return;
            }

            var payload = node.path("payload");
            var vehicleId = UUID.fromString(payload.path("vehicleId").asText());
            var batteryKwh = new BigDecimal(payload.path("batteryCapacityKwh").asText());
            var maxKw = new BigDecimal(payload.path("maxChargePowerKw").asText());
            var connector = payload.path("connectorType").asText();
            var priority = payload.path("priorityClass").asText();

            var existing = vehicleRepo.findById(vehicleId);
            if (existing.isPresent()) {
                existing.get().update(batteryKwh, maxKw, connector, priority);
                vehicleRepo.save(existing.get());
            } else {
                vehicleRepo.save(VehicleProfile.create(vehicleId, batteryKwh, maxKw, connector, priority));
            }

            processedEventRepo.save(new ProcessedEvent(CONSUMER, eventId));
            ack.acknowledge();
            log.debug("Updated vehicle profile {} ({})", vehicleId, eventType);

        } catch (Exception e) {
            log.error("Error processing vehicle event: {}", e.getMessage(), e);
            throw new RuntimeException("Vehicle event processing failed", e);
        }
    }
}
