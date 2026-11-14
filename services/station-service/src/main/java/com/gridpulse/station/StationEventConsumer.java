package com.gridpulse.station;

import com.gridpulse.platform.messaging.EventEnvelope;
import com.gridpulse.platform.messaging.EventProcessor;
import com.gridpulse.platform.messaging.NonRetryableEventException;
import com.gridpulse.station.StationModel.FaultReason;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * Consumes (docs/contracts/event-catalog.md): session lifecycle events (claim confirm/release) and incident events
 * (only type TELEMETRY_SILENT). Every handler is idempotent and runs in one transaction with the dedupe record.
 */
@Component
public class StationEventConsumer {
    private static final Logger log = LoggerFactory.getLogger(StationEventConsumer.class);
    public static final String CONSUMER = "station-service";
    public static final String SESSION_TOPIC = "gridpulse.session.events.v1";
    public static final String INCIDENT_TOPIC = "gridpulse.incident.events.v1";

    private final EventProcessor processor;
    private final ClaimService claims;
    private final StationService stations;

    public StationEventConsumer(EventProcessor processor, ClaimService claims, StationService stations) {
        this.processor = processor;
        this.claims = claims;
        this.stations = stations;
    }

    @KafkaListener(topics = SESSION_TOPIC, groupId = CONSUMER)
    public void onSessionEvent(ConsumerRecord<String, String> rec) {
        processor.process(CONSUMER, rec.value(), env -> {
            switch (env.eventType()) {
                case "charging.started" -> claims.confirm(uuid(env, "sessionId"));
                case "charging.completed", "charging.failed", "charging.cancelled" -> {
                    int n = claims.releaseBySession(uuid(env, "sessionId"));
                    log.debug("{} for session -> released {} claim(s)", env.eventType(), n);
                }
                default -> { /* other session events are not relevant to Station */ }
            }
        });
    }

    @KafkaListener(topics = INCIDENT_TOPIC, groupId = CONSUMER)
    public void onIncidentEvent(ConsumerRecord<String, String> rec) {
        processor.process(CONSUMER, rec.value(), env -> {
            if (!"TELEMETRY_SILENT".equals(env.payload().path("type").asString())) return;
            if (!"CHARGER".equals(env.payload().path("subjectType").asString())) return;
            UUID chargerId = uuid(env, "subjectId");
            try {
                switch (env.eventType()) {
                    case "incident.created" -> stations.faultCharger(chargerId, FaultReason.TELEMETRY_SILENT, env.eventId());
                    case "incident.resolved" -> stations.recoverCharger(chargerId, FaultReason.TELEMETRY_SILENT, env.eventId());
                    default -> { }
                }
            } catch (com.gridpulse.platform.web.ApiException e) {
                if (e.code() != com.gridpulse.platform.web.ErrorCode.NOT_FOUND) throw e;
                // Unknown charger in an incident subject: not retryable, acknowledge and keep going (visible in the log, never blocks the partition).
                log.warn("incident {} refers to unknown charger {}: {}", env.eventType(), chargerId, e.getMessage());
            }
        });
    }

    private static UUID uuid(EventEnvelope env, String field) {
        String v = env.payload().path(field).asString();
        try {
            return UUID.fromString(v);
        } catch (IllegalArgumentException e) {
            throw new NonRetryableEventException("payload." + field + " is not a UUID: " + v);
        }
    }
}
