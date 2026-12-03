package com.gridpulse.grid.config;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import java.nio.charset.StandardCharsets;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.springframework.boot.kafka.autoconfigure.KafkaProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.MicrometerConsumerListener;
import org.springframework.kafka.listener.ConsumerRecordRecoverer;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.ExponentialBackOff;

import java.util.HashMap;

@Configuration
public class KafkaConfig {

    private final KafkaProperties kafkaProperties;

    public KafkaConfig(KafkaProperties kafkaProperties) {
        this.kafkaProperties = kafkaProperties;
    }

    @Bean
    public ConsumerFactory<String, String> consumerFactory(MeterRegistry meterRegistry) {
        var props = new HashMap<>(kafkaProperties.buildConsumerProperties());
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        var cf = new DefaultKafkaConsumerFactory<String, String>(props);
        cf.addListener(new MicrometerConsumerListener<>(meterRegistry));   // kafka_consumer_* (lag) metrics for the dashboards
        return cf;
    }

    /**
     * Poison messages must not block a partition (docs/architecture/03 section 5): after the bounded retries the record is published to
     * {@code <topic>.dlq} (partition 0) with the diagnostic headers the Incident service's DLQ inspection/replay expects, and the offset moves on.
     * If the DLQ publish itself fails the exception propagates and the record is retried, so nothing is dropped silently.
     */
    @Bean
    public DeadLetterPublishingRecoverer deadLetterRecoverer() {
        var props = new HashMap<>(kafkaProperties.buildProducerProperties());
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        var template = new KafkaTemplate<String, String>(new DefaultKafkaProducerFactory<>(props));
        var recoverer = new DeadLetterPublishingRecoverer(template, (rec, ex) -> new TopicPartition(rec.topic() + ".dlq", 0));
        recoverer.setHeadersFunction((rec, ex) -> {
            var h = new RecordHeaders();
            var cause = ex;   // keeps the listener method (which service/consumer failed) in the header
            h.add("x-dlq-reason", "PROCESSING_FAILED".getBytes(StandardCharsets.UTF_8));
            h.add("x-dlq-exception", (cause.getClass().getName() + ": " + cause.getMessage()).getBytes(StandardCharsets.UTF_8));
            h.add("x-original-topic", rec.topic().getBytes(StandardCharsets.UTF_8));
            h.add("x-original-partition", String.valueOf(rec.partition()).getBytes(StandardCharsets.UTF_8));
            h.add("x-original-offset", String.valueOf(rec.offset()).getBytes(StandardCharsets.UTF_8));
            for (var hd : rec.headers()) {
                if (hd.key().equals("traceparent") || hd.key().equals("x-correlation-id") || hd.key().equals("x-event-id") || hd.key().equals("x-event-type")) {
                    h.add(hd);
                }
            }
            return h;
        });
        return recoverer;
    }

    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, String> kafkaListenerContainerFactory(DeadLetterPublishingRecoverer deadLetterRecoverer,
                                                                                                  ConsumerFactory<String, String> consumerFactory, MeterRegistry meterRegistry) {
        var factory = new ConcurrentKafkaListenerContainerFactory<String, String>();
        factory.setConsumerFactory(consumerFactory);
        factory.getContainerProperties().setObservationEnabled(true);   // consumer spans, parent = traceparent record header
        factory.getContainerProperties().setAckMode(ContainerProperties.AckMode.MANUAL_IMMEDIATE);

        // Retry: 3 attempts with exponential backoff (200ms -> 400ms -> 800ms)
        var backoff = new ExponentialBackOff(200L, 2.0);
        backoff.setMaxAttempts(3);
        var errorHandler = new DefaultErrorHandler(countingRecoverer(deadLetterRecoverer, meterRegistry), backoff);
        // manual ack mode: without this the dead-lettered record's offset is not committed (lag stays 1, reprocessed after a restart)
        errorHandler.setCommitRecovered(true);
        factory.setCommonErrorHandler(errorHandler);

        return factory;
    }

    /** Counts every dead-lettered record (gridpulse_dlq_messages_total{topic}) before it is published to the .dlq topic. */
    private static ConsumerRecordRecoverer countingRecoverer(DeadLetterPublishingRecoverer delegate, MeterRegistry registry) {
        return (rec, ex) -> {
            delegate.accept(rec, ex);
            registry.counter("gridpulse_dlq_messages_total", "topic", rec.topic()).increment();
        };
    }
}
