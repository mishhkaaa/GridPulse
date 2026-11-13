package com.gridpulse.testsupport;

import java.io.IOException;
import java.nio.file.Files;
import java.time.Instant;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Builds contract-compliant events from docs/contracts/events/examples (the single source of fixtures).
 * Each call returns a fresh copy with a new eventId so tests never collide on idempotency keys.
 */
public final class EventFixtures {
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private EventFixtures() {}

    public static ObjectNode example(String eventType) {
        try {
            JsonNode n = MAPPER.readTree(Files.readString(RepoPaths.eventExamples().resolve(eventType + ".v1.example.json")));
            ObjectNode o = (ObjectNode) n.deepCopy();
            o.put("eventId", UUID.randomUUID().toString());
            o.put("occurredAt", Instant.now().toString());
            return o;
        } catch (IOException e) {
            throw new IllegalArgumentException("no example for " + eventType, e);
        }
    }

    /** Example with selected payload fields overridden; aggregateId is re-derived from {@code aggregateKeyField} if given. */
    public static ObjectNode example(String eventType, String aggregateKeyField, Object... payloadKeyValues) {
        ObjectNode o = example(eventType);
        ObjectNode p = (ObjectNode) o.get("payload");
        for (int i = 0; i < payloadKeyValues.length; i += 2) {
            String k = (String) payloadKeyValues[i];
            Object v = payloadKeyValues[i + 1];
            if (v == null) p.putNull(k);
            else if (v instanceof Number n) p.set(k, MAPPER.valueToTree(n));
            else if (v instanceof Boolean b) p.put(k, b);
            else if (v instanceof JsonNode j) p.set(k, j);
            else p.put(k, v.toString());
        }
        if (aggregateKeyField != null && p.has(aggregateKeyField)) {
            o.put("aggregateId", p.get(aggregateKeyField).asString());
        }
        return o;
    }

    public static String json(JsonNode n) { return n.toString(); }
}
