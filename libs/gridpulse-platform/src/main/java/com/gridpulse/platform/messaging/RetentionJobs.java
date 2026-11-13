package com.gridpulse.platform.messaging;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;

/** Hourly housekeeping of the per-service technical tables (04 section 6). Tables a service does not have are skipped. */
public class RetentionJobs {
    private static final Logger log = LoggerFactory.getLogger(RetentionJobs.class);
    private final JdbcClient jdbc;

    public RetentionJobs(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Scheduled(initialDelay = 60_000, fixedDelay = 3_600_000)
    public void purge() {
        try {
            run("processed_events", "DELETE FROM processed_events WHERE processed_at < now() - interval '14 days'");
            run("outbox_events", "DELETE FROM outbox_events WHERE published_at IS NOT NULL AND published_at < now() - interval '3 days'");
            run("idempotency_keys", "DELETE FROM idempotency_keys WHERE created_at < now() - interval '24 hours'");
        } catch (Exception e) {
            log.warn("retention purge failed: {}", e.toString());
        }
    }

    private void run(String table, String sql) {
        Boolean exists = jdbc.sql("SELECT to_regclass(:t) IS NOT NULL").param("t", table).query(Boolean.class).single();
        if (Boolean.TRUE.equals(exists)) {
            int n = jdbc.sql(sql).update();
            if (n > 0) log.info("retention: removed {} rows from {}", n, table);
        }
    }
}
