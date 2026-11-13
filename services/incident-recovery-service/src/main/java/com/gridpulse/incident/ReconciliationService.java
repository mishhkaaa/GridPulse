package com.gridpulse.incident;

import com.gridpulse.incident.Reconciler.Finding;
import com.gridpulse.platform.web.ApiException;
import com.gridpulse.platform.web.ErrorCode;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/** Run lifecycle around {@link Reconciler}: one run at a time (database-enforced), asynchronous execution, stored findings. */
@Service
public class ReconciliationService {
    private static final Logger log = LoggerFactory.getLogger(ReconciliationService.class);

    public record Run(UUID runId, String status, boolean dryRun, Instant startedAt, Instant finishedAt, List<Finding> findings) {}
    public record RunPage(List<Run> items, int page, int size, long totalItems, int totalPages) {}

    private final JdbcClient jdbc;
    private final Reconciler reconciler;
    private final IncidentProperties props;
    private final MeterRegistry registry;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "reconciliation");
        t.setDaemon(true);
        return t;
    });

    public ReconciliationService(JdbcClient jdbc, Reconciler reconciler, IncidentProperties props, MeterRegistry registry) {
        this.jdbc = jdbc;
        this.reconciler = reconciler;
        this.props = props;
        this.registry = registry;
    }

    @PreDestroy
    void shutdown() { executor.shutdown(); }

    /** Marks runs that were RUNNING when a previous instance died as FAILED, so a crash can never block reconciliation forever. */
    @Scheduled(initialDelay = 5_000, fixedDelay = 60_000)
    public void failStaleRuns() {
        try {
            int n = jdbc.sql("UPDATE reconciliation_runs SET status = 'FAILED', finished_at = now() WHERE status = 'RUNNING' AND started_at < now() - interval '10 minutes'").update();
            if (n > 0) log.warn("marked {} stale reconciliation run(s) FAILED", n);
        } catch (Exception e) {
            log.warn("stale-run check failed: {}", e.toString());
        }
    }

    @Scheduled(initialDelayString = "${gridpulse.incident.reconciliation.initial-delay-ms:30000}", fixedDelayString = "${gridpulse.incident.reconciliation.interval-ms:60000}")
    public void scheduled() {
        if (!props.reconciliation().enabled()) return;
        try {
            start(false);
        } catch (ApiException e) {
            log.debug("scheduled reconciliation skipped: {}", e.getMessage());
        }
    }

    /** Starts a run asynchronously. @throws ApiException CONFLICT if a run is already RUNNING. */
    public Run start(boolean dryRun) {
        UUID id = UUID.randomUUID();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        try {
            jdbc.sql("INSERT INTO reconciliation_runs(run_id, status, dry_run, started_at) VALUES (:id, 'RUNNING', :d, :now)")
                    .param("id", id).param("d", dryRun).param("now", Timestamp.from(now)).update();
        } catch (DuplicateKeyException e) {
            UUID running = jdbc.sql("SELECT run_id FROM reconciliation_runs WHERE status = 'RUNNING'").query(UUID.class).optional().orElse(null);
            throw new ApiException(ErrorCode.CONFLICT, "a reconciliation run is already in progress: " + running);
        }
        executor.submit(() -> execute(id, dryRun));
        return new Run(id, "RUNNING", dryRun, now, null, List.of());
    }

    private void execute(UUID id, boolean dryRun) {
        String status = "COMPLETED";
        try {
            List<Finding> findings = reconciler.run(id, dryRun);
            for (Finding f : findings) {
                jdbc.sql("INSERT INTO reconciliation_findings(run_id, check_code, subject_id, action, outcome) VALUES (:r, :c, :s, :a, :o)")
                        .param("r", id).param("c", f.check()).param("s", f.subjectId()).param("a", f.action()).param("o", f.outcome()).update();
            }
            log.info("reconciliation run {} ({}) finished with {} finding(s)", id, dryRun ? "dry-run" : "live", findings.size());
        } catch (Exception e) {
            status = "FAILED";
            log.error("reconciliation run {} failed", id, e);
        } finally {
            jdbc.sql("UPDATE reconciliation_runs SET status = :s, finished_at = now() WHERE run_id = :id").param("s", status).param("id", id).update();
            registry.counter("gridpulse_reconciliation_runs_total", "status", status).increment();
        }
    }

    public Run get(UUID id) {
        Run base = jdbc.sql("SELECT * FROM reconciliation_runs WHERE run_id = :id").param("id", id).query(ReconciliationService::map).optional()
                .orElseThrow(() -> ApiException.notFound("reconciliation run", id));
        List<Finding> findings = jdbc.sql("SELECT check_code, subject_id, action, outcome FROM reconciliation_findings WHERE run_id = :id ORDER BY id").param("id", id)
                .query((rs, i) -> new Finding(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4))).list();
        return new Run(base.runId(), base.status(), base.dryRun(), base.startedAt(), base.finishedAt(), findings);
    }

    public RunPage list(int page, int size) {
        long total = jdbc.sql("SELECT count(*) FROM reconciliation_runs").query(Long.class).single();
        var items = jdbc.sql("SELECT * FROM reconciliation_runs ORDER BY started_at DESC LIMIT :s OFFSET :o").param("s", size).param("o", (long) page * size).query(ReconciliationService::map).list();
        return new RunPage(items, page, size, total, (int) Math.ceil(total / (double) size));
    }

    private static Run map(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        Timestamp fin = rs.getTimestamp("finished_at");
        return new Run(rs.getObject("run_id", UUID.class), rs.getString("status"), rs.getBoolean("dry_run"), rs.getTimestamp("started_at").toInstant(), fin == null ? null : fin.toInstant(), List.of());
    }
}
