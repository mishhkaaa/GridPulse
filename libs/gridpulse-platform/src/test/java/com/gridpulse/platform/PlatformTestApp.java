package com.gridpulse.platform;

import com.gridpulse.platform.messaging.EventEnvelope;
import com.gridpulse.platform.messaging.EventProcessor;
import com.gridpulse.platform.web.ApiException;
import com.gridpulse.platform.web.ErrorCode;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@SpringBootApplication
public class PlatformTestApp {

    /** Test consumer: records applied events; fails on demand to exercise retry and DLQ. */
    @Component
    public static class TestConsumer {
        public static final String TOPIC_PROP = "test.topic";
        public final List<EventEnvelope> applied = new CopyOnWriteArrayList<>();
        public final AtomicInteger attempts = new AtomicInteger();
        private final EventProcessor processor;

        public TestConsumer(EventProcessor processor) {
            this.processor = processor;
        }

        @KafkaListener(topics = "${test.topic}", groupId = "${test.group}")
        public void on(ConsumerRecord<String, String> rec) {
            attempts.incrementAndGet();
            processor.process("test-consumer", rec.value(), env -> {
                if ("TRANSIENT_FAIL".equals(env.payload().path("registrationNumber").asString())) {
                    throw new IllegalStateException("simulated transient failure");
                }
                applied.add(env);
            });
        }
    }

    public record Body(@NotBlank String name, @Min(1) int count) {}

    @RestController
    public static class TestController {
        @PostMapping("/t/validate")
        public String validate(@Valid @RequestBody Body b) { return "ok"; }

        @GetMapping("/t/missing/{id}")
        public String missing(@PathVariable UUID id) { throw ApiException.notFound("thing", id); }

        @GetMapping("/t/conflict")
        public String conflict() { throw new ApiException(ErrorCode.INSUFFICIENT_CAPACITY, "only 2.1 kW available"); }

        @GetMapping("/t/boom")
        public String boom() { throw new IllegalStateException("secret internals"); }
    }

}
