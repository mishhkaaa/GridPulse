package com.gridpulse.station;

import com.gridpulse.platform.web.ApiException;
import com.gridpulse.platform.web.ErrorCode;
import com.gridpulse.station.StationModel.*;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Exclusive charger claims (INV-3). Exclusivity is enforced by two partial unique indexes, so even concurrent callers
 * and concurrent service instances cannot create two active claims for one charger or one session.
 * Lifecycle: HELD (TTL) -> CONFIRMED (charging.started) -> RELEASED (terminal session event, DELETE, or TTL expiry of a HELD claim).
 */
@Service
public class ClaimService {
    private static final Logger log = LoggerFactory.getLogger(ClaimService.class);
    private static final String ACTIVE = "status IN ('HELD','CONFIRMED')";

    private final JdbcClient jdbc;
    private final MeterRegistry registry;
    private final Counter expired;
    private final Counter confirmMissing;

    public ClaimService(JdbcClient jdbc, MeterRegistry registry) {
        this.jdbc = jdbc;
        this.registry = registry;
        this.expired = Counter.builder("gridpulse_claims_expired_total").register(registry);
        this.confirmMissing = Counter.builder("gridpulse_claim_confirm_missing_total").register(registry);
    }

    public record ClaimResult(Claim claim, boolean created) {}

    @Transactional
    public ClaimResult claim(UUID chargerId, UUID sessionId, Integer ttlSec) {
        var charger = jdbc.sql("""
                SELECT c.faulted, s.status FROM chargers c JOIN stations s ON s.station_id = c.station_id
                WHERE c.charger_id = :id FOR SHARE OF c
                """).param("id", chargerId).query((rs, i) -> new Object[]{rs.getBoolean("faulted"), rs.getString("status")}).optional()
                .orElseThrow(() -> ApiException.notFound("charger", chargerId));

        // Idempotency: the session already holds a claim?
        Optional<Claim> mine = activeForSession(sessionId);
        if (mine.isPresent()) {
            if (mine.get().chargerId().equals(chargerId)) {
                count("existing");
                return new ClaimResult(mine.get(), false);
            }
            count("conflict");
            throw new ApiException(ErrorCode.CONFLICT, "session " + sessionId + " already holds a claim on another charger");
        }
        if ((Boolean) charger[0] || "OFFLINE".equals(charger[1])) {
            count("unavailable");
            throw new ApiException(ErrorCode.CHARGER_UNAVAILABLE, "charger " + chargerId + " is " + ((Boolean) charger[0] ? "faulted" : "on an offline station"));
        }
        int ttl = ttlSec == null ? 60 : ttlSec;
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        int inserted = jdbc.sql("""
                INSERT INTO charger_claims(claim_id, charger_id, session_id, status, expires_at, created_at)
                VALUES (:id, :charger, :session, 'HELD', :exp, :now) ON CONFLICT DO NOTHING
                """).param("id", UUID.randomUUID()).param("charger", chargerId).param("session", sessionId)
                .param("exp", Timestamp.from(now.plusSeconds(ttl))).param("now", Timestamp.from(now)).update();
        if (inserted == 1) {
            count("created");
            return new ClaimResult(activeForSession(sessionId).orElseThrow(), true);
        }
        // Lost a race on one of the unique indexes: decide whether the winner is this same request (idempotent) or someone else.
        Optional<Claim> winner = activeForSession(sessionId);
        if (winner.isPresent() && winner.get().chargerId().equals(chargerId)) {
            count("existing");
            return new ClaimResult(winner.get(), false);
        }
        count("unavailable");
        throw new ApiException(ErrorCode.CHARGER_UNAVAILABLE, "charger " + chargerId + " is already claimed by another session");
    }

    /** HELD -> CONFIRMED on charging.started. A missing claim is an anomaly (expired before start): counted, left to reconciliation R3. */
    @Transactional
    public void confirm(UUID sessionId) {
        int n = jdbc.sql("UPDATE charger_claims SET status = 'CONFIRMED', expires_at = NULL WHERE session_id = :s AND status = 'HELD'").param("s", sessionId).update();
        if (n == 0) {
            boolean alreadyConfirmed = Boolean.TRUE.equals(jdbc.sql("SELECT EXISTS(SELECT 1 FROM charger_claims WHERE session_id = :s AND status = 'CONFIRMED')")
                    .param("s", sessionId).query(Boolean.class).single());
            if (!alreadyConfirmed) {
                confirmMissing.increment();
                log.warn("charging.started for session {} but no HELD claim exists (expired or never created)", sessionId);
            }
        }
    }

    /** Release by session on terminal events; idempotent. */
    @Transactional
    public int releaseBySession(UUID sessionId) {
        int n = jdbc.sql("UPDATE charger_claims SET status = 'RELEASED', released_at = now() WHERE session_id = :s AND " + ACTIVE).param("s", sessionId).update();
        if (n > 0) count("released");
        return n;
    }

    @Transactional
    public void release(UUID chargerId, UUID sessionId) {
        int n = jdbc.sql("UPDATE charger_claims SET status = 'RELEASED', released_at = now() WHERE charger_id = :c AND session_id = :s AND " + ACTIVE)
                .param("c", chargerId).param("s", sessionId).update();
        if (n > 0) count("released");
    }

    @Transactional(readOnly = true)
    public ClaimPage list(int page, int size, ClaimStatus status, UUID sessionId) {
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        if (status != null) where.append(" AND status = :status");
        if (sessionId != null) where.append(" AND session_id = :sid");
        var count = jdbc.sql("SELECT count(*) FROM charger_claims" + where);
        var q = jdbc.sql("SELECT * FROM charger_claims" + where + " ORDER BY created_at, claim_id LIMIT :size OFFSET :off");
        if (status != null) { count = count.param("status", status.name()); q = q.param("status", status.name()); }
        if (sessionId != null) { count = count.param("sid", sessionId); q = q.param("sid", sessionId); }
        long total = count.query(Long.class).single();
        List<Claim> items = q.param("size", size).param("off", (long) page * size).query(ClaimService::map).list();
        return new ClaimPage(items, page, size, total, (int) Math.ceil(total / (double) size));
    }

    @Scheduled(fixedDelayString = "${gridpulse.station.claim-sweep-interval-ms:5000}")
    public void sweepExpired() {
        try {
            int n = sweepOnce();
            if (n > 0) log.info("released {} expired HELD claims", n);
        } catch (Exception e) {
            log.warn("claim sweep failed: {}", e.toString());
        }
    }

    @Transactional
    public int sweepOnce() {
        int n = jdbc.sql("UPDATE charger_claims SET status = 'RELEASED', released_at = now() WHERE status = 'HELD' AND expires_at < now()").update();
        if (n > 0) expired.increment(n);
        return n;
    }

    private Optional<Claim> activeForSession(UUID sessionId) {
        return jdbc.sql("SELECT * FROM charger_claims WHERE session_id = :s AND " + ACTIVE).param("s", sessionId).query(ClaimService::map).optional();
    }

    private void count(String result) {
        registry.counter("gridpulse_claims_total", "result", result).increment();
    }

    private static Claim map(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        Timestamp exp = rs.getTimestamp("expires_at");
        return new Claim(rs.getObject("charger_id", UUID.class), rs.getObject("session_id", UUID.class), ClaimStatus.valueOf(rs.getString("status")),
                exp == null ? null : exp.toInstant(), rs.getTimestamp("created_at").toInstant());
    }
}
