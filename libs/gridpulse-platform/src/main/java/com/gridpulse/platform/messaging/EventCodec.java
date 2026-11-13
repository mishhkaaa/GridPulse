package com.gridpulse.platform.messaging;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.slf4j.MDC;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Builds, serializes and parses envelopes. Parsing problems are non-retryable by definition (poison message). */
public class EventCodec {
    public static final String MDC_CORRELATION_ID = "correlationId";
    private final ObjectMapper mapper;

    public EventCodec(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    public ObjectMapper mapper() { return mapper; }

    /** New envelope for a state change that just committed. Correlation id comes from the MDC if present, else a new one. */
    public EventEnvelope create(String eventType, String producer, String aggregateType, UUID aggregateId,
                                UUID causationId, Object payload) {
        return new EventEnvelope(UUID.randomUUID(), eventType, 1, Instant.now().truncatedTo(ChronoUnit.MILLIS), producer,
                aggregateType, aggregateId, currentCorrelationId(), causationId, mapper.valueToTree(payload));
    }

    /** Same, but the flow continues the correlation id of the event that caused it. */
    public EventEnvelope createCausedBy(EventEnvelope cause, String eventType, String producer, String aggregateType,
                                        UUID aggregateId, Object payload) {
        return new EventEnvelope(UUID.randomUUID(), eventType, 1, Instant.now().truncatedTo(ChronoUnit.MILLIS), producer,
                aggregateType, aggregateId, cause.correlationId() != null ? cause.correlationId() : currentCorrelationId(),
                cause.eventId(), mapper.valueToTree(payload));
    }

    public static UUID currentCorrelationId() {
        String c = MDC.get(MDC_CORRELATION_ID);
        if (c != null) {
            try { return UUID.fromString(c); } catch (IllegalArgumentException ignored) { /* fall through */ }
        }
        return UUID.randomUUID();
    }

    public String toJson(EventEnvelope e) {
        return mapper.writeValueAsString(e);
    }

    public EventEnvelope parse(String json) {
        try {
            JsonNode n = mapper.readTree(json);
            for (String f : new String[]{"eventId", "eventType", "schemaVersion", "occurredAt", "producer", "aggregateType", "aggregateId", "payload"}) {
                if (!n.hasNonNull(f)) throw new NonRetryableEventException("missing envelope field '" + f + "'");
            }
            int version = n.get("schemaVersion").asInt();
            if (version != 1) throw new NonRetryableEventException("UNSUPPORTED_VERSION " + version);
            return new EventEnvelope(
                    UUID.fromString(n.get("eventId").asString()),
                    n.get("eventType").asString(),
                    version,
                    Instant.parse(n.get("occurredAt").asString()),
                    n.get("producer").asString(),
                    n.get("aggregateType").asString(),
                    UUID.fromString(n.get("aggregateId").asString()),
                    n.hasNonNull("correlationId") ? UUID.fromString(n.get("correlationId").asString()) : null,
                    n.hasNonNull("causationId") ? UUID.fromString(n.get("causationId").asString()) : null,
                    n.get("payload"));
        } catch (NonRetryableEventException e) {
            throw e;
        } catch (JacksonException | IllegalArgumentException | java.time.format.DateTimeParseException e) {
            throw new NonRetryableEventException("unparseable event: " + e.getMessage(), e);
        }
    }
}
