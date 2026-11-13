package com.gridpulse.incident;

import com.gridpulse.platform.messaging.EventProcessor;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Event intake and periodic detectors. One consumer group over the streams the incident rules observe; every event is applied
 * idempotently (dedupe + effect in one transaction), so redelivery, replay and consumer restarts cannot duplicate incidents.
 */
@Component
public class IncidentConsumers {
    private static final Logger log = LoggerFactory.getLogger(IncidentConsumers.class);
    public static final String CONSUMER = "incident-recovery-service";

    private final EventProcessor processor;
    private final IncidentService incidents;

    public IncidentConsumers(EventProcessor processor, IncidentService incidents) {
        this.processor = processor;
        this.incidents = incidents;
    }

    @KafkaListener(topics = {"gridpulse.station.events.v1", "gridpulse.grid.events.v1", "gridpulse.session.events.v1", "gridpulse.metering.progress.v1"}, groupId = CONSUMER)
    public void on(ConsumerRecord<String, String> rec) {
        processor.process(CONSUMER, rec.value(), incidents::apply);
    }

    @Scheduled(fixedDelayString = "${gridpulse.incident.detector-interval-ms:5000}")
    public void detectors() {
        try {
            incidents.detectTelemetrySilence();
            incidents.escalateOverdue();
        } catch (Exception e) {
            log.warn("incident detector tick failed: {}", e.toString());
        }
    }
}
