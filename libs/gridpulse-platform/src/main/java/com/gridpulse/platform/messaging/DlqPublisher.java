package com.gridpulse.platform.messaging;

import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.KafkaTemplate;

/** Publishes a record to {@code <topic>.dlq} (single partition) with diagnostic headers, then counts it. */
public class DlqPublisher {
    private static final Logger log = LoggerFactory.getLogger(DlqPublisher.class);
    private final KafkaTemplate<String, String> kafka;
    private final MeterRegistry registry;

    public DlqPublisher(KafkaTemplate<String, String> kafka, MeterRegistry registry) {
        this.kafka = kafka;
        this.registry = registry;
    }

    public static String dlqTopic(String topic) {
        return topic.endsWith(".dlq") ? topic : topic + ".dlq";
    }

    public void publish(ConsumerRecord<?, ?> rec, String reason, Throwable cause) {
        String key = rec.key() == null ? null : rec.key().toString();
        String value = rec.value() == null ? null : rec.value().toString();
        ProducerRecord<String, String> pr = new ProducerRecord<>(dlqTopic(rec.topic()), 0, key, value);
        add(pr, "x-dlq-reason", reason);
        if (cause != null) add(pr, "x-dlq-exception", cause.getClass().getName() + ": " + cause.getMessage());
        add(pr, "x-original-topic", rec.topic());
        add(pr, "x-original-partition", String.valueOf(rec.partition()));
        add(pr, "x-original-offset", String.valueOf(rec.offset()));
        rec.headers().forEach(h -> {
            if (h.key().equals("traceparent") || h.key().equals("x-correlation-id") || h.key().equals("x-event-id") || h.key().equals("x-event-type")) {
                pr.headers().add(h);
            }
        });
        try {
            kafka.send(pr).get(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("DLQ publish interrupted", e);
        } catch (Exception e) {
            // Never drop a poison message silently: failing here makes the listener retry the record.
            throw new IllegalStateException("could not publish to DLQ " + pr.topic(), e);
        }
        registry.counter("gridpulse_dlq_messages_total", "topic", rec.topic()).increment();
        log.error("dead-lettered record {}-{}@{} to {}: {}", rec.topic(), rec.partition(), rec.offset(), pr.topic(), reason);
    }

    private static void add(ProducerRecord<String, String> pr, String k, String v) {
        pr.headers().add(new RecordHeader(k, v.getBytes(StandardCharsets.UTF_8)));
    }
}
