package com.gridpulse.metering;

import com.gridpulse.platform.messaging.EventProcessor;
import java.util.List;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.ExponentialBackOff;
import org.springframework.stereotype.Component;

/** Kafka listeners of the Metering Service: raw telemetry (batch) and session lifecycle context (record, idempotent). */
@Configuration
public class MeteringConsumers {
    public static final String CONSUMER = "metering-service";
    public static final String TELEMETRY_TOPIC = "gridpulse.telemetry.raw.v1";
    public static final String SESSION_TOPIC = "gridpulse.session.events.v1";

    /** Batch container factory: one poll = one transaction = one bulk insert. Offsets are committed after the whole batch commits. */
    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, String> telemetryBatchFactory(ConsumerFactory<String, String> consumerFactory) {
        ConcurrentKafkaListenerContainerFactory<String, String> f = new ConcurrentKafkaListenerContainerFactory<>();
        f.setConsumerFactory(consumerFactory);
        f.setBatchListener(true);
        // Invalid readings are dead-lettered one by one inside IngestService. Anything that still fails the whole batch is a transient
        // infrastructure problem (database down, Kafka hiccup): retry with capped backoff and NEVER dead-letter valid readings. The
        // backlog simply shows up as consumer lag (backpressure) and drains when the dependency returns; inserts are idempotent.
        ExponentialBackOff backOff = new ExponentialBackOff(500L, 2.0);
        backOff.setMaxInterval(10_000L);
        f.setCommonErrorHandler(new DefaultErrorHandler(backOff));
        f.getContainerProperties().setObservationEnabled(true);
        return f;
    }

    @Component
    public static class Listeners {
        private final IngestService ingest;
        private final EventProcessor processor;
        private final SessionContextService context;

        public Listeners(IngestService ingest, EventProcessor processor, SessionContextService context) {
            this.ingest = ingest;
            this.processor = processor;
            this.context = context;
        }

        @KafkaListener(topics = TELEMETRY_TOPIC, groupId = CONSUMER, containerFactory = "telemetryBatchFactory")
        public void onTelemetry(List<ConsumerRecord<String, String>> records) {
            ingest.ingest(records);
        }

        @KafkaListener(topics = SESSION_TOPIC, groupId = CONSUMER)
        public void onSessionEvent(ConsumerRecord<String, String> rec) {
            processor.process(CONSUMER, rec.value(), context::apply);
        }
    }
}
