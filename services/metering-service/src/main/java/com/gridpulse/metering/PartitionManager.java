package com.gridpulse.metering;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Daily range partitions of meter_readings (UTC days). Partitions are created ahead of need (startup, hourly, and on demand before an
 * insert) and dropped after the retention window (04 section 6). No DEFAULT partition exists, so an insert for a missing day would fail:
 * the ingest path therefore calls {@link #ensure} first.
 */
@Component
public class PartitionManager implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(PartitionManager.class);
    private static final DateTimeFormatter SUFFIX = DateTimeFormatter.BASIC_ISO_DATE;
    private static final String PREFIX = "meter_readings_";

    private final JdbcClient jdbc;
    private final MeteringProperties props;
    private final Set<LocalDate> known = ConcurrentHashMap.newKeySet();

    public PartitionManager(JdbcClient jdbc, MeteringProperties props) {
        this.jdbc = jdbc;
        this.props = props;
    }

    /** Runs before listeners are fully busy: today-1 .. today+2. */
    @Override
    public void run(ApplicationArguments args) {
        maintain();
    }

    @Scheduled(initialDelay = 300_000, fixedDelay = 3_600_000)
    public void maintain() {
        try {
            LocalDate today = LocalDate.now(ZoneOffset.UTC);
            for (int d = -1; d <= 2; d++) ensure(today.plusDays(d));
            dropExpired(today);
        } catch (Exception e) {
            log.warn("partition maintenance failed: {}", e.toString());
        }
    }

    public void ensure(Iterable<LocalDate> days) {
        for (LocalDate d : days) ensure(d);
    }

    public void ensure(LocalDate day) {
        if (known.contains(day)) return;
        String name = PREFIX + day.format(SUFFIX);
        // Names and dates are generated here, never from input, so the DDL below is injection-free.
        jdbc.sql("CREATE TABLE IF NOT EXISTS " + name + " PARTITION OF meter_readings FOR VALUES FROM ('" + day + " 00:00:00+00') TO ('" + day.plusDays(1) + " 00:00:00+00')").update();
        known.add(day);
    }

    void dropExpired(LocalDate today) {
        LocalDate cutoff = today.minusDays(props.retentionDays());
        List<String> names = jdbc.sql("""
                SELECT c.relname FROM pg_inherits i JOIN pg_class c ON c.oid = i.inhrelid JOIN pg_class p ON p.oid = i.inhparent
                WHERE p.relname = 'meter_readings' AND c.relname LIKE 'meter_readings\\_%'
                """).query(String.class).list();
        for (String n : names) {
            try {
                LocalDate d = LocalDate.parse(n.substring(PREFIX.length()), SUFFIX);
                if (d.isBefore(cutoff)) {
                    jdbc.sql("DROP TABLE IF EXISTS " + n).update();
                    known.remove(d);
                    log.info("dropped expired partition {}", n);
                }
            } catch (RuntimeException e) {
                log.warn("ignoring unexpected partition name {}", n);
            }
        }
    }
}
