package com.gridpulse.metering;

import com.gridpulse.metering.ProgressEmitter.State;
import com.gridpulse.platform.messaging.DlqPublisher;
import com.gridpulse.platform.messaging.EventCodec;
import com.gridpulse.platform.messaging.NonRetryableEventException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Telemetry ingestion (docs/services/metering-service.md section 8).
 * <ul>
 *   <li>Idempotent: bulk INSERT ... ON CONFLICT DO NOTHING; only newly inserted rows influence state.</li>
 *   <li>Energy is cumulative: delivered = GREATEST(old, new) - redelivery can not double-count by construction.</li>
 *   <li>Out-of-order: all readings are stored; "latest" values follow the highest seq, not arrival order.</li>
 *   <li>Poison readings are dead-lettered individually after the batch commits, never failing the batch.</li>
 * </ul>
 */
@Service
public class IngestService {
    private static final Logger log = LoggerFactory.getLogger(IngestService.class);

    private final EventCodec codec;
    private final JdbcTemplate jdbcTemplate;
    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final PartitionManager partitions;
    private final ProgressEmitter progress;
    private final LoadCache loadCache;
    private final DlqPublisher dlq;
    private final MeteringProperties props;
    private final Counter ingested;
    private final Counter duplicates;
    private final Counter invalid;
    private final Counter late;
    private final Timer batchTimer;
    private final DistributionSummary batchSize;
    private final AtomicLong newestMeasuredMs = new AtomicLong(0);

    public IngestService(EventCodec codec, JdbcTemplate jdbcTemplate, JdbcClient jdbc, TransactionTemplate tx, PartitionManager partitions,
                         ProgressEmitter progress, LoadCache loadCache, DlqPublisher dlq, MeteringProperties props, MeterRegistry registry) {
        this.codec = codec;
        this.jdbcTemplate = jdbcTemplate;
        this.jdbc = jdbc;
        this.tx = tx;
        this.partitions = partitions;
        this.progress = progress;
        this.loadCache = loadCache;
        this.dlq = dlq;
        this.props = props;
        this.ingested = Counter.builder("gridpulse_meter_readings_ingested_total").register(registry);
        this.duplicates = Counter.builder("gridpulse_meter_readings_duplicate_total").register(registry);
        this.invalid = Counter.builder("gridpulse_meter_readings_invalid_total").register(registry);
        this.late = Counter.builder("gridpulse_meter_readings_unattached_total").description("stored but no ACTIVE/PAUSED session context (parked or finalized)").register(registry);
        this.batchTimer = Timer.builder("gridpulse_telemetry_batch_seconds").publishPercentileHistogram().register(registry);
        this.batchSize = DistributionSummary.builder("gridpulse_telemetry_batch_size").register(registry);
        Gauge.builder("gridpulse_telemetry_ingest_lag_seconds", this, s -> {
            long n = s.newestMeasuredMs.get();
            return n == 0 ? 0 : Math.max(0, (System.currentTimeMillis() - n) / 1000.0);
        }).description("now minus measuredAt of the newest handled reading").register(registry);
    }

    public record Result(int received, int invalid, int inserted, int duplicates, int progressEvents) {}

    /** Per-session aggregate of the newly inserted rows of one batch. */
    record Agg(Reading latest, java.math.BigDecimal maxCumulative) {}

    /** Pure aggregation: latest = highest seq (ties: latest measuredAt), maxCumulative = highest cumulative energy. */
    static Map<UUID, Agg> aggregate(List<Reading> inserted) {
        Map<UUID, Agg> out = new LinkedHashMap<>();
        for (Reading r : inserted) {
            out.merge(r.sessionId(), new Agg(r, r.cumulativeEnergyKwh()), (a, b) -> new Agg(
                    a.latest().seq() > b.latest().seq() || (a.latest().seq() == b.latest().seq() && a.latest().measuredAt().isAfter(b.latest().measuredAt())) ? a.latest() : b.latest(),
                    a.maxCumulative().max(b.maxCumulative())));
        }
        return out;
    }

    public Result ingest(List<ConsumerRecord<String, String>> records) {
        long t0 = System.nanoTime();
        Instant now = Instant.now();
        List<Reading> valid = new ArrayList<>(records.size());
        List<Object[]> poison = new ArrayList<>();
        for (ConsumerRecord<String, String> rec : records) {
            try {
                valid.add(Reading.from(codec.parse(rec.value()), now, props.retentionDays(), props.maxPowerKw()));
            } catch (NonRetryableEventException e) {
                poison.add(new Object[]{rec, e});
            }
        }
        Result result = new Result(records.size(), poison.size(), 0, 0, 0);
        if (!valid.isEmpty()) {
            Set<LocalDate> days = valid.stream().map(r -> r.measuredAt().atOffset(ZoneOffset.UTC).toLocalDate()).collect(Collectors.toSet());
            partitions.ensure(days);
            Object[] out = tx.execute(status -> persist(valid, records.size(), poison.size()));
            result = (Result) out[0];
            @SuppressWarnings("unchecked") List<Runnable> afterCommit = (List<Runnable>) out[1];
            afterCommit.forEach(Runnable::run);
        }
        for (Object[] p : poison) {
            invalid.increment();
            dlq.publish((ConsumerRecord<?, ?>) p[0], "NON_RETRYABLE: " + ((Exception) p[1]).getMessage(), (Exception) p[1]);
        }
        batchTimer.record(System.nanoTime() - t0, java.util.concurrent.TimeUnit.NANOSECONDS);
        batchSize.record(records.size());
        return result;
    }

    private Object[] persist(List<Reading> valid, int received, int invalidCount) {
        int[] counts = jdbcTemplate.batchUpdate("""
                INSERT INTO meter_readings(session_id, seq, charger_id, measured_at, power_kw, cumulative_energy_kwh, soc_percent)
                VALUES (?,?,?,?,?,?,?) ON CONFLICT DO NOTHING
                """, new org.springframework.jdbc.core.BatchPreparedStatementSetter() {
            @Override public void setValues(PreparedStatement ps, int i) throws SQLException {
                Reading r = valid.get(i);
                ps.setObject(1, r.sessionId());
                ps.setLong(2, r.seq());
                ps.setObject(3, r.chargerId());
                ps.setTimestamp(4, Timestamp.from(r.measuredAt()));
                ps.setBigDecimal(5, r.powerKw());
                ps.setBigDecimal(6, r.cumulativeEnergyKwh());
                ps.setBigDecimal(7, r.socPercent());
            }
            @Override public int getBatchSize() { return valid.size(); }
        });
        List<Reading> fresh = new ArrayList<>();
        int dup = 0;
        for (int i = 0; i < counts.length; i++) {
            // java.sql.Statement.SUCCESS_NO_INFO (-2) means "executed, count unknown": treat as inserted (the PK still guarantees uniqueness).
            if (counts[i] == 0) dup++;
            else fresh.add(valid.get(i));
        }
        ingested.increment(fresh.size());
        duplicates.increment(dup);
        valid.stream().map(r -> r.measuredAt().toEpochMilli()).max(Long::compare).ifPresent(m -> newestMeasuredMs.accumulateAndGet(m, Math::max));

        int events = 0;
        List<Runnable> afterCommit = new ArrayList<>();
        for (var e : aggregate(fresh).entrySet()) {
            Reading latest = e.getValue().latest();
            State s = jdbc.sql("""
                    UPDATE session_meter_state SET
                      delivered_energy_kwh = GREATEST(delivered_energy_kwh, :cum),
                      latest_power_kw = CASE WHEN :seq > last_seq THEN :power ELSE latest_power_kw END,
                      latest_soc = CASE WHEN :seq > last_seq THEN :soc ELSE latest_soc END,
                      last_measured_at = CASE WHEN :seq > last_seq THEN :at ELSE last_measured_at END,
                      last_seq = GREATEST(last_seq, :seq),
                      updated_at = now()
                    WHERE session_id = :s AND status <> 'FINALIZED'
                    RETURNING session_id, charger_id, feeder_id, status, energy_requested_kwh, delivered_energy_kwh, latest_power_kw, latest_soc,
                              last_seq, last_measured_at, last_progress_emitted_at, target_notified,
                              (last_progress_emitted_at IS NULL OR now() - last_progress_emitted_at >= make_interval(secs => :minSec)) AS due
                    """)
                    .param("cum", e.getValue().maxCumulative()).param("seq", latest.seq()).param("power", latest.powerKw()).param("soc", latest.socPercent())
                    .param("at", Timestamp.from(latest.measuredAt())).param("s", e.getKey()).param("minSec", props.progressMinIntervalMs() / 1000.0)
                    .query(IngestService::mapState).optional().orElse(null);
            if (s == null) {
                late.increment(); // no context yet (parked until charging.started arrives) or session already finalized
                continue;
            }
            if (progress.emitIfDue(s, latest.envelope(), false)) events++;
            if ("ACTIVE".equals(s.status())) {
                afterCommit.add(() -> loadCache.put(s.feederId(), s.sessionId(), s.latestPowerKw().doubleValue(), s.lastMeasuredAt()));
            }
        }
        return new Object[]{new Result(received, invalidCount, fresh.size(), dup, events), afterCommit};
    }

    static State mapState(java.sql.ResultSet rs, int i) throws SQLException {
        Timestamp last = rs.getTimestamp("last_measured_at");
        Timestamp emitted = rs.getTimestamp("last_progress_emitted_at");
        return new State(rs.getObject("session_id", UUID.class), rs.getObject("charger_id", UUID.class), rs.getObject("feeder_id", UUID.class), rs.getString("status"),
                rs.getBigDecimal("energy_requested_kwh"), rs.getBigDecimal("delivered_energy_kwh"), rs.getBigDecimal("latest_power_kw"), rs.getBigDecimal("latest_soc"),
                rs.getLong("last_seq"), last == null ? null : last.toInstant(), emitted == null ? null : emitted.toInstant(), rs.getBoolean("target_notified"), rs.getBoolean("due"));
    }
}
