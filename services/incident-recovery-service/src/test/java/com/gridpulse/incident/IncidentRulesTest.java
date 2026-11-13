package com.gridpulse.incident;

import static org.assertj.core.api.Assertions.assertThat;

import com.gridpulse.incident.IncidentModel.*;
import com.gridpulse.incident.IncidentRules.Action;
import com.gridpulse.incident.IncidentRules.Kind;
import com.gridpulse.platform.messaging.EventEnvelope;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** Pure tests: event -> incident-action mapping and the incident state machine (no containers). */
class IncidentRulesTest {
    static final JsonMapper M = JsonMapper.builder().build();

    static EventEnvelope ev(String type, Map<String, Object> payload) {
        return new EventEnvelope(UUID.randomUUID(), type, 1, Instant.now(), "test", "X", UUID.randomUUID(), null, null, M.valueToTree(payload));
    }

    @Test
    void stationOfflineOpensOutageAndOnlineResolvesIt() {
        Action open = IncidentRules.forEvent(ev("station.offline", Map.of("stationId", "S1", "reason", "HEARTBEAT_TIMEOUT"))).getFirst();
        assertThat(open.kind()).isEqualTo(Kind.OPEN);
        assertThat(open.type()).isEqualTo(IncidentType.STATION_OUTAGE);
        assertThat(open.severity()).isEqualTo(Severity.HIGH);
        assertThat(open.subjectId()).isEqualTo("S1");
        Action close = IncidentRules.forEvent(ev("station.online", Map.of("stationId", "S1"))).getFirst();
        assertThat(close.kind()).isEqualTo(Kind.RESOLVE);
        assertThat(close.type()).isEqualTo(IncidentType.STATION_OUTAGE);
        assertThat(close.resolution()).isEqualTo(Resolution.AUTO_RECOVERED);
    }

    @Test
    void chargerFaultOpensChargerFaultExceptWhenCausedByTelemetrySilence() {
        assertThat(IncidentRules.forEvent(ev("charger.faulted", Map.of("chargerId", "C1", "reason", "HARDWARE_FAULT"))).getFirst().type()).isEqualTo(IncidentType.CHARGER_FAULT);
        Action mit = IncidentRules.forEvent(ev("charger.faulted", Map.of("chargerId", "C1", "reason", "TELEMETRY_SILENT"))).getFirst();
        assertThat(mit.kind()).as("our own incident is being mitigated, no second incident").isEqualTo(Kind.MITIGATE);
        assertThat(mit.type()).isEqualTo(IncidentType.TELEMETRY_SILENT);
        assertThat(IncidentRules.forEvent(ev("charger.recovered", Map.of("chargerId", "C1"))).getFirst().type()).isEqualTo(IncidentType.CHARGER_FAULT);
    }

    @Test
    void capacityReductionOpensWithSeverityByCurtailmentAndIncreaseTriggersRestoreCheck() {
        Action plain = IncidentRules.forEvent(ev("grid.capacity.changed", Map.of("feederId", "F", "previousCapacityKw", 500, "newCapacityKw", 400, "curtailmentApplied", false))).getFirst();
        assertThat(plain.kind()).isEqualTo(Kind.OPEN);
        assertThat(plain.severity()).isEqualTo(Severity.HIGH);
        assertThat(plain.number()).isEqualTo(500.0);
        Action cut = IncidentRules.forEvent(ev("grid.capacity.changed", Map.of("feederId", "F", "previousCapacityKw", 500, "newCapacityKw", 100, "curtailmentApplied", true))).getFirst();
        assertThat(cut.severity()).isEqualTo(Severity.CRITICAL);
        Action up = IncidentRules.forEvent(ev("grid.capacity.changed", Map.of("feederId", "F", "previousCapacityKw", 100, "newCapacityKw", 500, "curtailmentApplied", false))).getFirst();
        assertThat(up.kind()).isEqualTo(Kind.RESOLVE_IF_CAPACITY_RESTORED);
        assertThat(up.number()).isEqualTo(500.0);
    }

    @Test
    void onlyInternalAndStationFailuresOfSessionsBecomeIncidents() {
        for (String r : new String[]{"INTERNAL", "STATION_FAILURE"}) {
            var actions = IncidentRules.forEvent(ev("charging.failed", Map.of("sessionId", "S", "reason", r)));
            assertThat(actions).extracting(Action::kind).contains(Kind.OPEN, Kind.LIVENESS_STOP);
        }
        for (String r : new String[]{"DEADLINE_PASSED", "PAUSE_TIMEOUT", "ALLOCATION_ATTEMPTS_EXHAUSTED"}) {
            assertThat(IncidentRules.forEvent(ev("charging.failed", Map.of("sessionId", "S", "reason", r)))).extracting(Action::kind).containsExactly(Kind.LIVENESS_STOP);
        }
    }

    @Test
    void sessionLifecycleEventsDriveTheLivenessWatch() {
        assertThat(IncidentRules.forEvent(ev("charging.started", Map.of("sessionId", "S", "chargerId", "C"))).getFirst().kind()).isEqualTo(Kind.LIVENESS_START);
        assertThat(IncidentRules.forEvent(ev("charging.paused", Map.of("sessionId", "S"))).getFirst().kind()).isEqualTo(Kind.LIVENESS_PAUSE);
        assertThat(IncidentRules.forEvent(ev("charging.resumed", Map.of("sessionId", "S"))).getFirst().kind()).isEqualTo(Kind.LIVENESS_RESUME);
        assertThat(IncidentRules.forEvent(ev("charging.completed", Map.of("sessionId", "S"))).getFirst().kind()).isEqualTo(Kind.LIVENESS_STOP);
        assertThat(IncidentRules.forEvent(ev("charging.cancelled", Map.of("sessionId", "S"))).getFirst().kind()).isEqualTo(Kind.LIVENESS_STOP);
        assertThat(IncidentRules.forEvent(ev("meter.progress.updated", Map.of("sessionId", "S", "chargerId", "C"))).getFirst().kind()).isEqualTo(Kind.LIVENESS_TOUCH);
    }

    @Test
    void irrelevantEventsProduceNoActions() {
        assertThat(IncidentRules.forEvent(ev("vehicle.registered", Map.of()))).isEmpty();
        assertThat(IncidentRules.forEvent(ev("allocation.created", Map.of()))).isEmpty();
    }

    @Test
    void incidentStateMachineAllowsOnlyOpenToMitigatingToResolved() {
        assertThat(IncidentStatus.OPEN.canMoveTo(IncidentStatus.MITIGATING)).isTrue();
        assertThat(IncidentStatus.OPEN.canMoveTo(IncidentStatus.RESOLVED)).isTrue();
        assertThat(IncidentStatus.MITIGATING.canMoveTo(IncidentStatus.RESOLVED)).isTrue();
        assertThat(IncidentStatus.MITIGATING.canMoveTo(IncidentStatus.OPEN)).isFalse();
        assertThat(IncidentStatus.RESOLVED.canMoveTo(IncidentStatus.OPEN)).isFalse();
        assertThat(IncidentStatus.RESOLVED.canMoveTo(IncidentStatus.MITIGATING)).isFalse();
        assertThat(IncidentStatus.OPEN.canMoveTo(IncidentStatus.OPEN)).isFalse();
    }

    @Test
    void severityEscalationStopsAtCritical() {
        assertThat(Severity.LOW.escalated()).isEqualTo(Severity.MEDIUM);
        assertThat(Severity.HIGH.escalated()).isEqualTo(Severity.CRITICAL);
        assertThat(Severity.CRITICAL.escalated()).isEqualTo(Severity.CRITICAL);
    }
}
