package com.gridpulse.metering;

import com.gridpulse.platform.web.ApiException;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Read side (contract: docs/contracts/openapi/metering-service.yaml). */
@Service
public class MeteringQueryService {
    public record ReadingView(UUID sessionId, UUID chargerId, long seq, Instant measuredAt, BigDecimal powerKw, BigDecimal cumulativeEnergyKwh, BigDecimal socPercent) {}
    public record ReadingPage(List<ReadingView> items, int page, int size, long totalItems, int totalPages) {}
    public record SessionMeterSummary(UUID sessionId, BigDecimal deliveredEnergyKwh, BigDecimal latestPowerKw, BigDecimal latestSocPercent,
                                      long readingCount, long lastSeq, long gapCount, Instant lastMeasuredAt) {}
    public record FeederLoad(UUID feederId, double measuredKw, int activeSessions, Instant asOf, boolean stale) {}

    private final JdbcClient jdbc;
    private final LoadCache loadCache;
    private final MeteringProperties props;

    public MeteringQueryService(JdbcClient jdbc, LoadCache loadCache, MeteringProperties props) {
        this.jdbc = jdbc;
        this.loadCache = loadCache;
        this.props = props;
    }

    @Transactional(readOnly = true)
    public ReadingPage readings(UUID sessionId, Instant from, Instant to, int page, int size) {
        StringBuilder where = new StringBuilder(" WHERE session_id = :s");
        if (from != null) where.append(" AND measured_at >= :from");
        if (to != null) where.append(" AND measured_at < :to");
        var count = jdbc.sql("SELECT count(*) FROM meter_readings" + where).param("s", sessionId);
        var q = jdbc.sql("SELECT * FROM meter_readings" + where + " ORDER BY seq, measured_at LIMIT :size OFFSET :off").param("s", sessionId);
        if (from != null) { count = count.param("from", Timestamp.from(from)); q = q.param("from", Timestamp.from(from)); }
        if (to != null) { count = count.param("to", Timestamp.from(to)); q = q.param("to", Timestamp.from(to)); }
        long total = count.query(Long.class).single();
        var items = q.param("size", size).param("off", (long) page * size).query((rs, i) -> new ReadingView(rs.getObject("session_id", UUID.class),
                rs.getObject("charger_id", UUID.class), rs.getLong("seq"), rs.getTimestamp("measured_at").toInstant(), rs.getBigDecimal("power_kw"),
                rs.getBigDecimal("cumulative_energy_kwh"), rs.getBigDecimal("soc_percent"))).list();
        return new ReadingPage(items, page, size, total, (int) Math.ceil(total / (double) size));
    }

    /**
     * Delivered energy = MAX(cumulative), never a sum. Works with or without session context (parked readings still produce a summary).
     * gapCount = lastSeq - readingCount, assuming seq starts at 1 and increases by 1 (informational).
     */
    @Transactional(readOnly = true)
    public SessionMeterSummary summary(UUID sessionId) {
        var row = jdbc.sql("""
                SELECT count(*) AS n, max(seq) AS last_seq, max(cumulative_energy_kwh) AS delivered, max(measured_at) AS last_at,
                       (SELECT power_kw FROM meter_readings WHERE session_id = :s ORDER BY seq DESC, measured_at DESC LIMIT 1) AS power,
                       (SELECT soc_percent FROM meter_readings WHERE session_id = :s ORDER BY seq DESC, measured_at DESC LIMIT 1) AS soc
                FROM meter_readings WHERE session_id = :s
                """).param("s", sessionId).query((rs, i) -> new Object[]{rs.getLong("n"), rs.getLong("last_seq"), rs.getBigDecimal("delivered"),
                rs.getTimestamp("last_at"), rs.getBigDecimal("power"), rs.getBigDecimal("soc")}).single();
        long n = (Long) row[0];
        if (n == 0) throw ApiException.notFound("meter data for session", sessionId);
        long lastSeq = (Long) row[1];
        return new SessionMeterSummary(sessionId, (BigDecimal) row[2], (BigDecimal) row[4], (BigDecimal) row[5], n, lastSeq,
                Math.max(0, lastSeq - n), ((Timestamp) row[3]).toInstant());
    }

    @Transactional(readOnly = true)
    public FeederLoad feederLoad(UUID feederId) {
        Boolean known = jdbc.sql("SELECT EXISTS(SELECT 1 FROM session_meter_state WHERE feeder_id = :f)").param("f", feederId).query(Boolean.class).single();
        if (!Boolean.TRUE.equals(known)) throw ApiException.notFound("feeder (no metered sessions)", feederId);
        Instant now = Instant.now();
        var cached = loadCache.read(feederId, now);
        if (cached.isPresent()) return new FeederLoad(feederId, round(cached.get().measuredKw()), cached.get().activeSessions(), now, false);
        // Redis unavailable: answer from PostgreSQL (authoritative) and say so.
        var row = jdbc.sql("""
                SELECT COALESCE(sum(latest_power_kw), 0) AS kw, count(*) AS n FROM session_meter_state
                WHERE feeder_id = :f AND status = 'ACTIVE' AND last_measured_at > now() - make_interval(secs => :ttl)
                """).param("f", feederId).param("ttl", props.loadTtlSec()).query((rs, i) -> new Object[]{rs.getDouble("kw"), rs.getInt("n")}).single();
        return new FeederLoad(feederId, round((Double) row[0]), (Integer) row[1], now, true);
    }

    private static double round(double v) { return Math.round(v * 1000.0) / 1000.0; }
}
