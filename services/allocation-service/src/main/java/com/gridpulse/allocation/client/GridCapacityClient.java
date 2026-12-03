package com.gridpulse.allocation.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.retry.annotation.Retry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * HTTP client for Grid Capacity Service (S2: reserve, S5: release).
 * Doc: docs/architecture/03-communication-patterns.md §2.1
 */
@Component
public class GridCapacityClient {

    private static final Logger log = LoggerFactory.getLogger(GridCapacityClient.class);

    private final RestTemplate restTemplate;
    private final ObjectMapper objectMapper;

    @Value("${gridpulse.grid.base-url:http://localhost:8083}")
    private String baseUrl;

    public GridCapacityClient(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
        this.restTemplate = new RestTemplate();
        // Set timeouts
        var factory = new org.springframework.http.client.SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(300);
        factory.setReadTimeout(800);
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
     * S2: Reserve capacity on a feeder. Idempotent on requestId.
     * @return ReservationResponse or null if rejected (409 INSUFFICIENT_CAPACITY)
     * @throws GridUnavailableException if Grid is down / circuit open
     */
    @CircuitBreaker(name = "grid-service", fallbackMethod = "reserveFallback")
    @Retry(name = "grid-service")
    public ReservationResponse reserve(UUID requestId, UUID sessionId, UUID feederId,
                                        BigDecimal requestedKw, BigDecimal minKw,
                                        int priority, int ttlSec) {
        var body = Map.of(
                "requestId", requestId.toString(),
                "sessionId", sessionId.toString(),
                "feederId", feederId.toString(),
                "requestedKw", requestedKw,
                "minKw", minKw,
                "priority", priority,
                "ttlSec", ttlSec
        );
        try {
            var response = restTemplate.postForEntity(
                    baseUrl + "/api/v1/reservations",
                    new HttpEntity<>(body, jsonHeaders()),
                    String.class);
            // Read the body as text and parse it with the Jackson 2 ObjectMapper this class already uses: under Spring Framework 7 RestTemplate's
            // message converters are Jackson 3, which cannot deserialize the Jackson 2 JsonNode type (every call failed with "Type definition error").
            var node = parseJson(objectMapper, response.getBody());
            return parseReservation(node);
        } catch (HttpClientErrorException e) {
            if (e.getStatusCode() == HttpStatus.CONFLICT) {
                var code = extractCode(e.getResponseBodyAsString());
                if ("INSUFFICIENT_CAPACITY".equals(code)) {
                    return null; // Caller handles this as rejected
                }
            }
            log.warn("Grid reserve failed: {} {}", e.getStatusCode(), e.getMessage());
            throw new GridUnavailableException("Grid reserve failed: " + e.getMessage(), e);
        }
    }

    /**
     * S5: Release a reservation. Best-effort cleanup.
     */
    @CircuitBreaker(name = "grid-service")
    public void release(UUID reservationId, String reason) {
        try {
            restTemplate.delete(baseUrl + "/api/v1/reservations/" + reservationId + "?reason=" + reason);
        } catch (Exception e) {
            log.warn("Failed to release reservation {} (will expire by TTL): {}", reservationId, e.getMessage());
        }
    }

    // Fallback when circuit is open
    public ReservationResponse reserveFallback(UUID requestId, UUID sessionId, UUID feederId,
                                                BigDecimal requestedKw, BigDecimal minKw,
                                                int priority, int ttlSec, Throwable t) {
        log.warn("Grid circuit open, rejecting reservation request for session {}", sessionId);
        throw new GridUnavailableException("Grid circuit open: " + t.getMessage(), t);
    }

    private ReservationResponse parseReservation(JsonNode node) {
        return new ReservationResponse(
                UUID.fromString(node.path("reservationId").asText()),
                UUID.fromString(node.path("requestId").asText()),
                UUID.fromString(node.path("feederId").asText()),
                new BigDecimal(node.path("grantedKw").asText()),
                Instant.parse(node.path("expiresAt").asText()),
                node.path("status").asText()
        );
    }

    private String extractCode(String body) {
        try {
            return objectMapper.readTree(body).path("code").asText();
        } catch (Exception e) {
            return "";
        }
    }

    private HttpHeaders jsonHeaders() {
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    public record ReservationResponse(
            UUID reservationId, UUID requestId, UUID feederId,
            BigDecimal grantedKw, Instant expiresAt, String status) {}

    public static class GridUnavailableException extends RuntimeException {
        public GridUnavailableException(String msg, Throwable cause) { super(msg, cause); }
    }

    private static JsonNode parseJson(com.fasterxml.jackson.databind.ObjectMapper mapper, String body) {
        try {
            return mapper.readTree(body);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("unparseable response body: " + e.getOriginalMessage(), e);
        }
    }
}
