package com.gridpulse.incident;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/**
 * The ONLY way the Incident & Recovery Service touches other services' data: their public REST APIs
 * (docs/contracts/openapi). It never reads or writes another service's database.
 */
public interface OwnerApi {

    /** Owner unreachable, timed out, circuit open, or answered 5xx. The finding is recorded FAILED and retried next run. */
    class OwnerUnavailableException extends RuntimeException {
        public OwnerUnavailableException(String message, Throwable cause) { super(message, cause); }
    }

    // ---- Grid Capacity Service
    List<JsonNode> listReservations(String status, int max);
    Optional<JsonNode> getReservation(UUID reservationId);
    List<JsonNode> listFeeders(int max);
    JsonNode auditFeeder(UUID feederId);
    void releaseReservation(UUID reservationId, String reason);

    // ---- Charging Session Service
    Optional<JsonNode> getSession(UUID sessionId);
    List<JsonNode> listActiveSessions(int max);
    void cancelSession(UUID sessionId, String reason);

    // ---- Station Service
    List<JsonNode> listClaims(String status, int max);
    void releaseClaim(UUID chargerId, UUID sessionId);
}
