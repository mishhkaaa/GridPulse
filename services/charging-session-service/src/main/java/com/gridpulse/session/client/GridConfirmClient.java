package com.gridpulse.session.client;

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

import java.util.UUID;

/**
 * S4: Session -> Grid confirm reservation.
 * HELD + not expired -> CONFIRMED (200).
 * Returns ConfirmResult indicating success or specific failure.
 * Doc: docs/architecture/03-communication-patterns.md §2.1 S4
 */
@Component
public class GridConfirmClient {

    private static final Logger log = LoggerFactory.getLogger(GridConfirmClient.class);

    private final RestTemplate restTemplate;
    private final ObjectMapper objectMapper;

    @Value("${gridpulse.grid.base-url:http://localhost:8083}")
    private String baseUrl;

    public GridConfirmClient(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
        this.restTemplate = new RestTemplate();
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

    public enum ConfirmOutcome { CONFIRMED, EXPIRED, RELEASED, GRID_UNAVAILABLE }

    @CircuitBreaker(name = "grid-confirm", fallbackMethod = "confirmFallback")
    @Retry(name = "grid-confirm")
    public ConfirmOutcome confirm(UUID reservationId) {
        try {
            restTemplate.postForEntity(
                    baseUrl + "/api/v1/reservations/" + reservationId + "/confirm",
                    new HttpEntity<>(null, jsonHeaders()),
                    String.class);
            return ConfirmOutcome.CONFIRMED;
        } catch (HttpClientErrorException e) {
            var code = extractCode(e.getResponseBodyAsString());
            return switch (code) {
                case "RESERVATION_EXPIRED"  -> ConfirmOutcome.EXPIRED;
                case "RESERVATION_RELEASED" -> ConfirmOutcome.RELEASED;
                default -> {
                    log.warn("Confirm returned {}: {}", e.getStatusCode(), code);
                    yield ConfirmOutcome.GRID_UNAVAILABLE;
                }
            };
        }
    }

    public ConfirmOutcome confirmFallback(UUID reservationId, Throwable t) {
        log.warn("Grid confirm circuit open for reservation {}", reservationId);
        return ConfirmOutcome.GRID_UNAVAILABLE;
    }

    private String extractCode(String body) {
        try { return objectMapper.readTree(body).path("code").asText(); }
        catch (Exception e) { return ""; }
    }

    private HttpHeaders jsonHeaders() {
        var h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        return h;
    }
}
