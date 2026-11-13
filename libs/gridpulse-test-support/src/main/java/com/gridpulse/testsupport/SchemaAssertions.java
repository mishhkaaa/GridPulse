package com.gridpulse.testsupport;

import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Validates event JSON against the authoritative JSON Schemas in docs/contracts/events/schemas.
 * Note: the library validates structure, types, enums, consts, required and additionalProperties;
 * string formats (uuid, date-time) are additionally checked by scripts/validate-contracts.py on the examples.
 */
public final class SchemaAssertions {
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final SchemaRegistry REGISTRY = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12);
    private static final Map<String, Schema> CACHE = new ConcurrentHashMap<>();

    private SchemaAssertions() {}

    public static Schema schemaFor(String eventType) {
        return CACHE.computeIfAbsent(eventType, t -> {
            try {
                String json = Files.readString(RepoPaths.eventSchemas().resolve(t + ".v1.schema.json"));
                return REGISTRY.getSchema(json);
            } catch (IOException e) {
                throw new IllegalArgumentException("no schema for event type " + t, e);
            }
        });
    }

    public static List<Error> validate(String eventType, JsonNode event) {
        return schemaFor(eventType).validate(event);
    }

    /** Throws AssertionError listing every violation if the event does not match its schema. */
    public static void assertValid(JsonNode event) {
        String type = event.path("eventType").asString();
        List<Error> errors = validate(type, event);
        if (!errors.isEmpty()) {
            StringBuilder sb = new StringBuilder("event '" + type + "' violates its schema:");
            errors.forEach(e -> sb.append("\n  - ").append(e.getMessage()));
            sb.append("\nevent: ").append(event);
            throw new AssertionError(sb.toString());
        }
    }

    public static void assertValid(String eventJson) {
        assertValid(MAPPER.readTree(eventJson));
    }
}
