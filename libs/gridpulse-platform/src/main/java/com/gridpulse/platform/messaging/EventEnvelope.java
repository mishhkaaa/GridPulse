package com.gridpulse.platform.messaging;

import java.time.Instant;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/**
 * The common event envelope (docs/contracts/event-catalog.md section 1). Payload stays a JsonNode so this library
 * carries no domain types (ADR-0012); services map payloads to their own records.
 */
public record EventEnvelope(
        UUID eventId,
        String eventType,
        int schemaVersion,
        Instant occurredAt,
        String producer,
        String aggregateType,
        UUID aggregateId,
        UUID correlationId,
        UUID causationId,
        JsonNode payload) {
}
