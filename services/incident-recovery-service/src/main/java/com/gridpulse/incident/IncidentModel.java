package com.gridpulse.incident;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Models of the Incident & Recovery Service (contract: docs/contracts/openapi/incident-recovery-service.yaml). */
public final class IncidentModel {
    private IncidentModel() {}

    public enum IncidentType { STATION_OUTAGE, CHARGER_FAULT, CAPACITY_REDUCTION, TELEMETRY_SILENT, SESSION_STUCK, CONSUMER_DLQ, RESERVATION_ORPHAN }
    public enum Severity {
        LOW, MEDIUM, HIGH, CRITICAL;
        public Severity escalated() { return this == CRITICAL ? CRITICAL : values()[ordinal() + 1]; }
    }
    public enum SubjectType { STATION, CHARGER, FEEDER, SESSION, TOPIC }
    public enum Resolution { AUTO_RECOVERED, REPAIRED_BY_RECONCILIATION, MANUAL }

    /** OPEN -> MITIGATING (a recovery action is in flight) -> RESOLVED; OPEN -> RESOLVED directly. RESOLVED is final: a recurrence is a NEW incident. */
    public enum IncidentStatus {
        OPEN, MITIGATING, RESOLVED;

        private static final Map<IncidentStatus, Set<IncidentStatus>> ALLOWED = Map.of(
                OPEN, Set.of(MITIGATING, RESOLVED),
                MITIGATING, Set.of(RESOLVED),
                RESOLVED, Set.of());

        public boolean canMoveTo(IncidentStatus next) { return ALLOWED.get(this).contains(next); }
    }

    public record Incident(UUID incidentId, IncidentType type, Severity severity, IncidentStatus status, SubjectType subjectType, String subjectId,
                           String summary, Instant openedAt, Instant resolvedAt, Resolution resolution, BigDecimal timeToRecoverSec) {}

    public record IncidentPage(List<Incident> items, int page, int size, long totalItems, int totalPages) {}

    // ---- event payloads (docs/contracts/events/schemas/incident.*.v1.schema.json)
    public record IncidentCreatedPayload(UUID incidentId, IncidentType type, Severity severity, SubjectType subjectType, String subjectId, Instant openedAt, String summary) {}
    public record IncidentResolvedPayload(UUID incidentId, IncidentType type, SubjectType subjectType, String subjectId, Instant resolvedAt, Resolution resolution, BigDecimal timeToRecoverSec) {}
}
