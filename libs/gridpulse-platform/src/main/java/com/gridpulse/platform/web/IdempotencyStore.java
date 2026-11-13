package com.gridpulse.platform.web;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Idempotency-Key support (docs/contracts/api-catalog.md). Usage inside ONE transaction together with the business write:
 * <pre>
 *   Optional&lt;Stored&gt; replay = store.begin(key, "POST /vehicles", IdempotencyStore.hash(canonicalBody));
 *   if (replay.isPresent()) return replay(response);
 *   ... do the work ...
 *   store.complete(key, 201, responseJson);
 * </pre>
 * Concurrent requests with the same key: the second INSERT blocks on the primary key until the first transaction ends,
 * then sees the stored result (or, if the first rolled back, proceeds itself) - so exactly one effect happens.
 */
public class IdempotencyStore {
    public record Stored(int status, String body) {}

    private final JdbcClient jdbc;

    public IdempotencyStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<Stored> begin(UUID key, String endpoint, String requestHash) {
        int inserted = jdbc.sql("""
                INSERT INTO idempotency_keys(idem_key, endpoint, request_hash, created_at) VALUES (:k, :e, :h, now())
                ON CONFLICT DO NOTHING
                """).param("k", key).param("e", endpoint).param("h", requestHash).update();
        if (inserted == 1) return Optional.empty();
        var row = jdbc.sql("SELECT endpoint, request_hash, response_status, response_body::text AS body FROM idempotency_keys WHERE idem_key = :k")
                .param("k", key)
                .query((rs, i) -> new Object[]{rs.getString("endpoint"), rs.getString("request_hash"), (Integer) rs.getObject("response_status"), rs.getString("body")})
                .single();
        if (!endpoint.equals(row[0]) || !requestHash.equals(row[1])) {
            throw new ApiException(ErrorCode.IDEMPOTENCY_KEY_REUSED, "Idempotency-Key was already used with a different request");
        }
        if (row[2] == null) {
            throw new ApiException(ErrorCode.CONFLICT, "a request with this Idempotency-Key is still in progress");
        }
        return Optional.of(new Stored((Integer) row[2], (String) row[3]));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void complete(UUID key, int status, String bodyJson) {
        jdbc.sql("UPDATE idempotency_keys SET response_status = :s, response_body = CAST(:b AS jsonb) WHERE idem_key = :k")
                .param("s", status).param("b", bodyJson).param("k", key).update();
    }

    public static String hash(String canonical) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
