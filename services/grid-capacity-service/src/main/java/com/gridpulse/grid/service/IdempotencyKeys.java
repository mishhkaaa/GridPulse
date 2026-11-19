package com.gridpulse.grid.service;

import com.gridpulse.grid.exception.GridCapacityException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Idempotency-Key support for POST /feeders (docs/contracts/openapi/common.yaml, docs/architecture/05 section 6):
 * same key + same body -> the SAME resource (no second session, no second charging.requested); same key + different body -> 422
 * IDEMPOTENCY_KEY_REUSED. Keys are retained 24 h. Both calls must run inside the business transaction.
 * Requests with the same key are serialised by a transaction-scoped advisory lock, so a retry that overlaps the original request waits
 * for it and then sees its stored result (exactly one effect).
 */
@Component
public class IdempotencyKeys {
    private static final Logger log = LoggerFactory.getLogger(IdempotencyKeys.class);
    private final JdbcTemplate jdbc;

    public IdempotencyKeys(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** @return the id of the resource created by the first request with this key, or empty if the key is new. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<UUID> begin(UUID key, String endpoint, String canonicalBody) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", rs -> { }, key.toString());
        var rows = jdbc.query("SELECT endpoint, request_hash, response_body ->> 'id' AS id FROM idempotency_keys WHERE idem_key = ?",
                (rs, i) -> new String[]{rs.getString(1), rs.getString(2), rs.getString(3)}, key);
        if (rows.isEmpty()) return Optional.empty();
        var row = rows.get(0);
        if (!endpoint.equals(row[0]) || !hash(canonicalBody).equals(row[1])) {
            throw GridCapacityException.idempotencyKeyReused("Idempotency-Key " + key + " was already used with a different request");
        }
        log.info("Idempotent replay of {} with key {} -> resource {}", endpoint, key, row[2]);
        return Optional.of(UUID.fromString(row[2]));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void complete(UUID key, String endpoint, String canonicalBody, int status, UUID resourceId) {
        jdbc.update("INSERT INTO idempotency_keys(idem_key, endpoint, request_hash, response_status, response_body) VALUES (?, ?, ?, ?, CAST(? AS jsonb))",
                key, endpoint, hash(canonicalBody), status, "{\"id\":\"" + resourceId + "\"}");
    }

    @Scheduled(fixedDelayString = "${gridpulse.idempotency.cleanup-interval-ms:3600000}", initialDelay = 60000)
    @Transactional
    public void purgeExpired() {
        int n = jdbc.update("DELETE FROM idempotency_keys WHERE created_at < now() - interval '24 hours'");
        if (n > 0) log.info("Purged {} expired idempotency keys", n);
    }

    static String hash(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
