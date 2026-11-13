package com.gridpulse.incident;

import com.gridpulse.incident.IncidentModel.*;
import com.gridpulse.platform.messaging.EventEnvelope;
import java.util.List;
import tools.jackson.databind.JsonNode;

/**
 * Pure mapping from an observed event to incident actions (docs/services/incident-recovery-service.md section 5).
 * No I/O, no clock: every rule is unit-testable. The service executes the returned actions idempotently.
 */
public final class IncidentRules {
    private IncidentRules() {}

    public enum Kind { OPEN, MITIGATE, RESOLVE, RESOLVE_IF_CAPACITY_RESTORED, LIVENESS_START, LIVENESS_PAUSE, LIVENESS_RESUME, LIVENESS_STOP, LIVENESS_TOUCH }

    /** @param context free text/number carried to the service (e.g. previous capacity, charger id) */
    public record Action(Kind kind, IncidentType type, SubjectType subjectType, String subjectId, Severity severity, String summary,
                         Resolution resolution, Double number, String text) {
        static Action open(IncidentType t, SubjectType st, String id, Severity sev, String summary, Double number) {
            return new Action(Kind.OPEN, t, st, id, sev, summary, null, number, null);
        }
        static Action resolve(IncidentType t, SubjectType st, String id, Resolution r) {
            return new Action(Kind.RESOLVE, t, st, id, null, null, r, null, null);
        }
        static Action mitigate(IncidentType t, SubjectType st, String id, String note) {
            return new Action(Kind.MITIGATE, t, st, id, null, note, null, null, null);
        }
        static Action liveness(Kind k, String sessionId, String chargerId) {
            return new Action(k, null, SubjectType.SESSION, sessionId, null, null, null, null, chargerId);
        }
    }

    public static List<Action> forEvent(EventEnvelope e) {
        JsonNode p = e.payload();
        return switch (e.eventType()) {
            case "station.offline" -> List.of(Action.open(IncidentType.STATION_OUTAGE, SubjectType.STATION, s(p, "stationId"), Severity.HIGH,
                    "Station " + s(p, "stationId") + " offline (" + s(p, "reason") + ")", null));
            case "station.online" -> List.of(Action.resolve(IncidentType.STATION_OUTAGE, SubjectType.STATION, s(p, "stationId"), Resolution.AUTO_RECOVERED));
            case "charger.faulted" -> "TELEMETRY_SILENT".equals(s(p, "reason"))
                    // Caused by our own telemetry-silent incident: the incident is now being mitigated, no second incident for the same fact.
                    ? List.of(Action.mitigate(IncidentType.TELEMETRY_SILENT, SubjectType.CHARGER, s(p, "chargerId"), "charger marked FAULTED by Station Service"))
                    : List.of(Action.open(IncidentType.CHARGER_FAULT, SubjectType.CHARGER, s(p, "chargerId"), Severity.MEDIUM,
                            "Charger " + s(p, "chargerId") + " faulted (" + s(p, "reason") + ")", null));
            case "charger.recovered" -> List.of(Action.resolve(IncidentType.CHARGER_FAULT, SubjectType.CHARGER, s(p, "chargerId"), Resolution.AUTO_RECOVERED));
            case "grid.capacity.changed" -> capacity(p);
            case "charging.started" -> List.of(Action.liveness(Kind.LIVENESS_START, s(p, "sessionId"), s(p, "chargerId")));
            case "charging.paused" -> List.of(Action.liveness(Kind.LIVENESS_PAUSE, s(p, "sessionId"), null));
            case "charging.resumed" -> List.of(Action.liveness(Kind.LIVENESS_RESUME, s(p, "sessionId"), null));
            case "charging.completed", "charging.cancelled" -> List.of(Action.liveness(Kind.LIVENESS_STOP, s(p, "sessionId"), null));
            case "charging.failed" -> failed(p);
            case "meter.progress.updated" -> List.of(new Action(Kind.LIVENESS_TOUCH, null, SubjectType.SESSION, s(p, "sessionId"), null, null, null, null, s(p, "chargerId")));
            default -> List.of();
        };
    }

    private static List<Action> capacity(JsonNode p) {
        double prev = p.path("previousCapacityKw").asDouble();
        double next = p.path("newCapacityKw").asDouble();
        String feeder = s(p, "feederId");
        if (next < prev) {
            boolean curtailed = p.path("curtailmentApplied").asBoolean(false);
            return List.of(Action.open(IncidentType.CAPACITY_REDUCTION, SubjectType.FEEDER, feeder, curtailed ? Severity.CRITICAL : Severity.HIGH,
                    "Feeder " + feeder + " capacity reduced " + prev + " -> " + next + " kW" + (curtailed ? " (sessions curtailed)" : ""), prev));
        }
        return List.of(new Action(Kind.RESOLVE_IF_CAPACITY_RESTORED, IncidentType.CAPACITY_REDUCTION, SubjectType.FEEDER, feeder, null, null,
                Resolution.AUTO_RECOVERED, next, null));
    }

    private static List<Action> failed(JsonNode p) {
        String sid = s(p, "sessionId");
        String reason = s(p, "reason");
        java.util.ArrayList<Action> out = new java.util.ArrayList<>();
        out.add(Action.liveness(Kind.LIVENESS_STOP, sid, null));
        if ("INTERNAL".equals(reason) || "STATION_FAILURE".equals(reason)) {
            out.add(Action.open(IncidentType.SESSION_STUCK, SubjectType.SESSION, sid, Severity.MEDIUM, "Session " + sid + " failed (" + reason + ")", null));
        }
        return out;
    }

    private static String s(JsonNode p, String f) {
        return p.path(f).asString("");
    }
}
