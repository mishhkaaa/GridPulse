package com.gridpulse.allocation.client;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.retry.annotation.Retry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;

import java.util.Map;
import java.util.UUID;

/**
 * HTTP client for Station Service (S3: claim charger, S5: release claim).
 * Doc: docs/architecture/03-communication-patterns.md §2.1
 */
@Component
public class StationClient {

    private static final Logger log = LoggerFactory.getLogger(StationClient.class);

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    private final RestTemplate restTemplate;

    @Value("${gridpulse.station.base-url:http://localhost:8082}")
    private String baseUrl;

    public StationClient() {
        this.restTemplate = new RestTemplate();
        var factory = new org.springframework.http.client.SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(300);
        factory.setReadTimeout(500);
        this.restTemplate.setRequestFactory(factory);
    }

    /**
     * A bare {@code new RestTemplate()} has no ObservationRegistry: no client span and no traceparent header, so the called service's server span started
     * a SEPARATE trace (found by the tracing verification: REST calls were missing from the distributed trace). The registry is set when Spring provides it.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setObservationRegistry(io.micrometer.observation.ObservationRegistry registry) {
        this.restTemplate.setObservationRegistry(registry);
    }

    /**
     * S3: Claim a charger for a session. Idempotent on (chargerId, sessionId).
     * @return ClaimResponse on success
     * @throws ChargerConflictException if charger already claimed by another session (409)
     * @throws StationUnavailableException if station is unreachable or circuit open
     */
    @CircuitBreaker(name = "station-service", fallbackMethod = "claimFallback")
    @Retry(name = "station-service")
    public ClaimResponse claim(UUID chargerId, UUID sessionId) {
        var body = Map.of("sessionId", sessionId.toString());
        try {
            var response = restTemplate.postForEntity(
                    baseUrl + "/api/v1/chargers/" + chargerId + "/claims",
                    new HttpEntity<>(body, jsonHeaders()),
                    String.class);
            // Read the body as text and parse it with the Jackson 2 ObjectMapper this class already uses: under Spring Framework 7 RestTemplate's
            // message converters are Jackson 3, which cannot deserialize the Jackson 2 JsonNode type (every call failed with "Type definition error").
            var node = parseJson(JSON, response.getBody());
            // Contract (station-service.yaml Claim): {chargerId, sessionId, status, expiresAt, createdAt}. There is NO claimId field: parsing one made
            // every claim fail with IllegalArgumentException, which the circuit-breaker fallback reported as STATION_UNAVAILABLE.
            return new ClaimResponse(
                    UUID.fromString(node.path("chargerId").asText()),
                    UUID.fromString(node.path("sessionId").asText()),
                    node.path("status").asText()
            );
        } catch (HttpClientErrorException e) {
            if (e.getStatusCode() == HttpStatus.CONFLICT) {
                throw new ChargerConflictException("Charger " + chargerId + " already claimed");
            }
            log.warn("Station claim failed: {} {}", e.getStatusCode(), e.getMessage());
            throw new StationUnavailableException("Station claim failed: " + e.getMessage(), e);
        }
    }

    /**
     * S5: Release a claim. Best-effort cleanup.
     */
    @CircuitBreaker(name = "station-service")
    public void releaseClaim(UUID chargerId, UUID sessionId) {
        try {
            restTemplate.delete(baseUrl + "/api/v1/chargers/" + chargerId + "/claims/" + sessionId);
        } catch (Exception e) {
            log.warn("Failed to release claim for charger {} session {} (will expire by TTL): {}",
                    chargerId, sessionId, e.getMessage());
        }
    }

    /**
     * A 409 means "this charger is taken by another session": an expected business outcome that AllocationService answers by trying the next
     * candidate. It must reach the caller unchanged. Resilience4j selects the most specific fallback, so without this overload the catch-all
     * Throwable fallback below rewrote every conflict into StationUnavailableException and no second charger was ever tried.
     */
    public ClaimResponse claimFallback(UUID chargerId, UUID sessionId, ChargerConflictException e) {
        throw e;
    }

    // Fallback when circuit is open
    public ClaimResponse claimFallback(UUID chargerId, UUID sessionId, Throwable t) {
        log.warn("Station circuit open, claim failed for charger {}", chargerId);
        throw new StationUnavailableException("Station circuit open: " + t.getMessage(), t);
    }

    private HttpHeaders jsonHeaders() {
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    public record ClaimResponse(UUID chargerId, UUID sessionId, String status) {}

    public static class ChargerConflictException extends RuntimeException {
        public ChargerConflictException(String msg) { super(msg); }
    }

    public static class StationUnavailableException extends RuntimeException {
        public StationUnavailableException(String msg, Throwable cause) { super(msg, cause); }
    }

    private static JsonNode parseJson(com.fasterxml.jackson.databind.ObjectMapper mapper, String body) {
        try {
            return mapper.readTree(body);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("unparseable response body: " + e.getOriginalMessage(), e);
        }
    }
}
