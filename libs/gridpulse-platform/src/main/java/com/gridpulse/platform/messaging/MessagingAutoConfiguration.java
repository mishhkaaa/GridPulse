package com.gridpulse.platform.messaging;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.tracing.Tracer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.backoff.ExponentialBackOff;
import tools.jackson.databind.ObjectMapper;

/** Wires the messaging building blocks. Everything is overridable with a bean of the same type. */
@AutoConfiguration
@EnableScheduling
@EnableConfigurationProperties(OutboxProperties.class)
public class MessagingAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public EventCodec eventCodec(ObjectMapper mapper) {
        return new EventCodec(mapper);
    }

    @Bean
    @ConditionalOnMissingBean
    public OutboxWriter outboxWriter(JdbcClient jdbc, EventCodec codec, ObjectProvider<Tracer> tracer) {
        return new OutboxWriter(jdbc, codec, tracer);
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "gridpulse.outbox", name = "enabled", havingValue = "true", matchIfMissing = true)
    public OutboxRelay outboxRelay(JdbcClient jdbc, KafkaTemplate<String, String> kafka, TransactionTemplate tx,
                                   EventCodec codec, OutboxProperties props, MeterRegistry registry) {
        return new OutboxRelay(jdbc, kafka, tx, codec, props, registry);
    }

    @Bean
    @ConditionalOnMissingBean
    public EventProcessor eventProcessor(EventCodec codec, JdbcClient jdbc, TransactionTemplate tx, MeterRegistry registry) {
        return new EventProcessor(codec, jdbc, tx, registry);
    }

    @Bean
    @ConditionalOnMissingBean
    public DlqPublisher dlqPublisher(KafkaTemplate<String, String> kafka, MeterRegistry registry) {
        return new DlqPublisher(kafka, registry);
    }

    /**
     * Retry transient failures 3 times (200/400/800 ms), then dead-letter and move on so a poison message never blocks a partition.
     * Contract violations skip the retries entirely.
     */
    @Bean
    @ConditionalOnMissingBean(CommonErrorHandler.class)
    public DefaultErrorHandler kafkaErrorHandler(DlqPublisher dlq) {
        ExponentialBackOff backOff = new ExponentialBackOff(200L, 2.0);
        backOff.setMaxAttempts(3);
        DefaultErrorHandler h = new DefaultErrorHandler((rec, ex) -> dlq.publish((ConsumerRecord<?, ?>) rec, reason(ex), ex), backOff);
        h.addNotRetryableExceptions(NonRetryableEventException.class);
        return h;
    }

    static String reason(Throwable ex) {
        Throwable t = ex;
        while (t.getCause() != null && !(t instanceof NonRetryableEventException)) t = t.getCause();
        return t instanceof NonRetryableEventException ? "NON_RETRYABLE: " + t.getMessage() : "RETRIES_EXHAUSTED: " + t.getClass().getSimpleName();
    }

    @Bean
    @ConditionalOnMissingBean
    public RetentionJobs retentionJobs(JdbcClient jdbc) {
        return new RetentionJobs(jdbc);
    }
}
