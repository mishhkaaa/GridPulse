package com.gridpulse.incident;

import com.gridpulse.incident.IncidentModel.IncidentType;
import com.gridpulse.incident.IncidentModel.Resolution;
import com.gridpulse.incident.IncidentModel.Severity;
import com.gridpulse.incident.IncidentModel.SubjectType;
import com.gridpulse.incident.OwnerApi.OwnerUnavailableException;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * Cross-service reconciliation R1-R5 (docs/architecture/05-consistency-and-transactions.md section 7).
 * Reads and repairs ONLY through {@link OwnerApi}. An inconsistency is repaired only when seen in two runs (events may simply be in flight);
 * R4 (feeder audit mismatch) is never auto-repaired - it is a defect and raises a CRITICAL incident.
 */
@Component
public class Reconciler {
    private static final Logger log = LoggerFactory.getLogger(Reconciler.class);
    static final Set<String> TERMINAL = Set.of("COMPLETED", "FAILED", "CANCELLED");

    public record Finding(String check, String subjectId, String action, String outcome) {}

    private record Candidate(String subjectId, String action, Runnable repair) {}

    private final OwnerApi owners;
    private final JdbcClient jdbc;
    private final IncidentService incidents;
    private final IncidentProperties props;
    private final MeterRegistry registry;
    private final Clock clock;

    public Reconciler(OwnerApi owners, JdbcClient jdbc, IncidentService incidents, IncidentProperties props, MeterRegistry registry, Clock clock) {
        this.owners = owners;
        this.jdbc = jdbc;
        this.incidents = incidents;
        this.props = props;
        this.registry = registry;
        this.clock = clock;
    }

    /** Executes all five checks. A check whose owner is unreachable yields a FAILED finding and leaves its observations untouched. */
    public List<Finding> run(UUID runId, boolean dryRun) {
        List<Finding> out = new ArrayList<>();
        int max = props.reconciliation().maxItemsPerCheck();
        Map<UUID, Optional<JsonNode>> sessionCache = new HashMap<>();
        check(out, runId, dryRun, "R1_ORPHAN_RESERVATION", () -> r1(max, sessionCache));
        check(out, runId, dryRun, "R2_SESSION_WITHOUT_RESERVATION", () -> r2(max));
        check(out, runId, dryRun, "R3_ORPHAN_CLAIM", () -> r3(max, sessionCache));
        r4(out, dryRun, max);
        check(out, runId, dryRun, "R5_STUCK_SESSION", () -> r5(max));
        out.forEach(f -> registry.counter("gridpulse_reconciliation_findings_total", "check", f.check().substring(0, 2), "outcome", f.outcome()).increment());
        return out;
    }

    private interface CandidateSource { List<Candidate> get(); }

    private void check(List<Finding> out, UUID runId, boolean dryRun, String code, CandidateSource source) {
        List<Candidate> candidates;
        try {
            candidates = source.get();
        } catch (OwnerUnavailableException e) {
            out.add(new Finding(code, "-", "check skipped: " + e.getMessage(), "FAILED"));
            log.warn("reconciliation {} skipped: {}", code, e.getMessage());
            return;
        }
        Set<String> current = new HashSet<>();
        for (Candidate c : candidates) {
            current.add(c.subjectId());
            boolean seenBefore = jdbc.sql("SELECT EXISTS(SELECT 1 FROM reconciliation_observations WHERE check_code = :c AND subject_id = :s)")
                    .param("c", code).param("s", c.subjectId()).query(Boolean.class).single();
            if (!seenBefore) {
                if (!dryRun) {
                    jdbc.sql("INSERT INTO reconciliation_observations(check_code, subject_id, first_run, last_run) VALUES (:c, :s, :r, :r) ON CONFLICT (check_code, subject_id) DO UPDATE SET last_run = :r")
                            .param("c", code).param("s", c.subjectId()).param("r", runId).update();
                }
                out.add(new Finding(code, c.subjectId(), "first observation, repair deferred: " + c.action(), "OBSERVED"));
                continue;
            }
            if (dryRun) {
                out.add(new Finding(code, c.subjectId(), c.action(), "WOULD_REPAIR"));
                continue;
            }
            try {
                c.repair().run();
                jdbc.sql("DELETE FROM reconciliation_observations WHERE check_code = :c AND subject_id = :s").param("c", code).param("s", c.subjectId()).update();
                recordRepairIncident(code, c);
                out.add(new Finding(code, c.subjectId(), c.action(), "REPAIRED"));
            } catch (OwnerUnavailableException e) {
                out.add(new Finding(code, c.subjectId(), c.action() + " (" + e.getMessage() + ")", "FAILED"));
            }
        }
        if (!dryRun) {
            // Inconsistencies that disappeared by themselves (in-flight events landed) are forgotten.
            for (String subject : jdbc.sql("SELECT subject_id FROM reconciliation_observations WHERE check_code = :c").param("c", code).query(String.class).list()) {
                if (!current.contains(subject)) {
                    jdbc.sql("DELETE FROM reconciliation_observations WHERE check_code = :c AND subject_id = :s").param("c", code).param("s", subject).update();
                }
            }
        }
    }

    private void recordRepairIncident(String code, Candidate c) {
        boolean stuck = code.startsWith("R5");
        IncidentType type = stuck ? IncidentType.SESSION_STUCK : IncidentType.RESERVATION_ORPHAN;
        SubjectType st = SubjectType.SESSION;
        String subject = c.subjectId();
        incidents.open(type, st, subject, stuck ? Severity.MEDIUM : Severity.LOW, code + ": " + c.action(), "{}", null);
        incidents.resolve(type, subject, Resolution.REPAIRED_BY_RECONCILIATION, null);
    }

    // ------------------------------------------------------------------ checks

    /** R1: an active reservation whose session is terminal or unknown holds capacity for nobody. */
    private List<Candidate> r1(int max, Map<UUID, Optional<JsonNode>> sessions) {
        List<Candidate> out = new ArrayList<>();
        List<JsonNode> all = new ArrayList<>(owners.listReservations("CONFIRMED", max));
        all.addAll(owners.listReservations("HELD", max));
        for (JsonNode r : all) {
            UUID reservationId = UUID.fromString(r.get("reservationId").asString());
            UUID sessionId = UUID.fromString(r.get("sessionId").asString());
            Optional<JsonNode> s = sessions.computeIfAbsent(sessionId, owners::getSession);
            if (s.isEmpty() || TERMINAL.contains(s.get().path("status").asString())) {
                String why = s.isEmpty() ? "unknown session" : "session " + s.get().path("status").asString();
                out.add(new Candidate(sessionId.toString(), "DELETE /api/v1/reservations/" + reservationId + "?reason=MANUAL_RECONCILIATION (" + why + ")",
                        () -> owners.releaseReservation(reservationId, "MANUAL_RECONCILIATION")));
            }
        }
        return out;
    }

    /** R2: a session that believes it holds capacity (RESERVED/CHARGING/PAUSED) but whose reservation is gone. */
    private List<Candidate> r2(int max) {
        List<Candidate> out = new ArrayList<>();
        for (JsonNode s : owners.listActiveSessions(max)) {
            String status = s.path("status").asString();
            if (!Set.of("RESERVED", "CHARGING", "PAUSED").contains(status) || !s.hasNonNull("reservationId")) continue;
            UUID reservationId = UUID.fromString(s.get("reservationId").asString());
            UUID sessionId = UUID.fromString(s.get("sessionId").asString());
            Optional<JsonNode> r = owners.getReservation(reservationId);
            if (r.isEmpty() || "RELEASED".equals(r.get().path("status").asString())) {
                out.add(new Candidate(sessionId.toString(), "POST /api/v1/sessions/" + sessionId + "/cancel {RECONCILIATION} (" + status + " without reservation)",
                        () -> owners.cancelSession(sessionId, "RECONCILIATION")));
            }
        }
        return out;
    }

    /** R3: an active charger claim whose session is terminal or unknown keeps a charger blocked. */
    private List<Candidate> r3(int max, Map<UUID, Optional<JsonNode>> sessions) {
        List<Candidate> out = new ArrayList<>();
        List<JsonNode> all = new ArrayList<>(owners.listClaims("CONFIRMED", max));
        all.addAll(owners.listClaims("HELD", max));
        for (JsonNode c : all) {
            UUID chargerId = UUID.fromString(c.get("chargerId").asString());
            UUID sessionId = UUID.fromString(c.get("sessionId").asString());
            Optional<JsonNode> s = sessions.computeIfAbsent(sessionId, owners::getSession);
            if (s.isEmpty() || TERMINAL.contains(s.get().path("status").asString())) {
                out.add(new Candidate(sessionId.toString(), "DELETE /api/v1/chargers/" + chargerId + "/claims/" + sessionId, () -> owners.releaseClaim(chargerId, sessionId)));
            }
        }
        return out;
    }

    /** R4: stored feeder counter differs from recomputed reservations (or exceeds capacity). Never auto-repaired. */
    private void r4(List<Finding> out, boolean dryRun, int max) {
        try {
            for (JsonNode f : owners.listFeeders(max)) {
                UUID feederId = UUID.fromString(f.get("feederId").asString());
                JsonNode audit = owners.auditFeeder(feederId);
                if (!audit.path("consistent").asBoolean(true)) {
                    String action = "feeder " + feederId + " audit inconsistent: stored " + audit.path("storedCommittedKw") + " kW, recomputed "
                            + audit.path("recomputedCommittedKw") + " kW, capacity " + audit.path("capacityKw") + " kW";
                    if (!dryRun) {
                        incidents.open(IncidentType.RESERVATION_ORPHAN, SubjectType.FEEDER, feederId.toString(), Severity.CRITICAL, "R4: " + action, "{}", null);
                    }
                    out.add(new Finding("R4_FEEDER_AUDIT", feederId.toString(), action, dryRun ? "WOULD_REPAIR" : "ESCALATED"));
                }
            }
        } catch (OwnerUnavailableException e) {
            out.add(new Finding("R4_FEEDER_AUDIT", "-", "check skipped: " + e.getMessage(), "FAILED"));
        }
    }

    /** R5: sessions stuck in RESERVED too long, or WAITING past their departure deadline. */
    private List<Candidate> r5(int max) {
        List<Candidate> out = new ArrayList<>();
        Instant now = clock.instant();
        Duration stuck = Duration.ofSeconds(props.reconciliation().stuckReservedAfterSec());
        for (JsonNode s : owners.listActiveSessions(max)) {
            String status = s.path("status").asString();
            UUID sessionId = UUID.fromString(s.get("sessionId").asString());
            String reason = null;
            if ("RESERVED".equals(status) && Instant.parse(s.path("updatedAt").asString()).isBefore(now.minus(stuck))) {
                reason = "RESERVED for more than " + stuck.toSeconds() + " s";
            } else if ("WAITING".equals(status) && Instant.parse(s.path("departureAt").asString()).isBefore(now)) {
                reason = "WAITING past departure deadline";
            }
            if (reason != null) {
                String r = reason;
                out.add(new Candidate(sessionId.toString(), "POST /api/v1/sessions/" + sessionId + "/cancel {RECONCILIATION} (" + r + ")",
                        () -> owners.cancelSession(sessionId, "RECONCILIATION")));
            }
        }
        return out;
    }
}
