package com.gridpulse.platform;

import com.gridpulse.testsupport.KafkaTestClient;
import com.gridpulse.testsupport.SharedInfra;
import java.util.UUID;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Base for integration tests: shared containers, private database, unique topic and group per test class. */
abstract class PlatformIT {
    static final SharedInfra.Db DB = SharedInfra.newDatabase();
    static final String TOPIC = "gridpulse.test." + UUID.randomUUID() + ".v1";
    static final String GROUP = "grp-" + UUID.randomUUID();

    static {
        try (KafkaTestClient k = KafkaTestClient.forSharedKafka()) {
            k.createTopics(1, TOPIC);
            k.createTopics(1, TOPIC + ".dlq");
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        SharedInfra.springProperties(DB, false).forEach((k, v) -> r.add(k, () -> v));
        r.add("test.topic", () -> TOPIC);
        r.add("test.group", () -> GROUP);
    }
}
