package com.gridpulse.incident;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import org.slf4j.MDC;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;

/**
 * HTTP implementation of {@link OwnerApi} (docs/architecture/06-resilience-and-recovery.md): bounded timeouts (connect 300 ms, read 2 s),
 * one retry for reads, a circuit breaker per owner, correlation id on every call. 404 on a read means "does not exist" (a normal answer);
 * 5xx, timeouts and open circuits are reported as {@link OwnerUnavailableException}.
 */
@Component
public class HttpOwnerApi implements OwnerApi {
    private final RestClient grid;
    private final RestClient session;
    private final RestClient station;
    private final Map<String, CircuitBreaker> breakers = new ConcurrentHashMap<>();

    public HttpOwnerApi(RestClient.Builder builder, IncidentProperties props) {
        var t = props.targets();
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofMillis(t.connectTimeoutMs())).build());
        factory.setReadTimeout(Duration.ofMillis(t.readTimeoutMs()));
        this.grid = builder.clone().baseUrl(t.gridUrl()).requestFactory(factory).build();
        this.session = builder.clone().baseUrl(t.sessionUrl()).requestFactory(factory).build();
        this.station = builder.clone().baseUrl(t.stationUrl()).requestFactory(factory).build();
    }

    private CircuitBreaker breaker(String name) {
        return breakers.computeIfAbsent(name, n -> CircuitBreaker.of(n, CircuitBreakerConfig.custom()
                .slidingWindowSize(20).minimumNumberOfCalls(5).failureRateThreshold(50f)
                .waitDurationInOpenState(Duration.ofSeconds(10)).permittedNumberOfCallsInHalfOpenState(3)
                // 4xx (including 404) is a valid answer, not an owner failure.
                .recordException(e -> e instanceof ResourceAccessException || e instanceof HttpServerErrorException).build()));
    }

    private <T> T call(String owner, boolean retry, Supplier<T> action) {
        CircuitBreaker cb = breaker(owner);
        RuntimeException last = null;
        for (int attempt = 0; attempt < (retry ? 2 : 1); attempt++) {
            try {
                return CircuitBreaker.decorateSupplier(cb, action).get();
            } catch (CallNotPermittedException e) {
                throw new OwnerUnavailableException(owner + " circuit open", e);
            } catch (ResourceAccessException | HttpServerErrorException e) {
                last = e;
            }
        }
        throw new OwnerUnavailableException(owner + " unavailable: " + last.getMessage(), last);
    }

    private static String corr() { return MDC.get("correlationId") == null ? UUID.randomUUID().toString() : MDC.get("correlationId"); }

    private List<JsonNode> pages(RestClient c, String owner, String path, int max) {
        List<JsonNode> out = new ArrayList<>();
        for (int page = 0; out.size() < max; page++) {
            int p = page;
            String sep = path.contains("?") ? "&" : "?";
            JsonNode body = call(owner, true, () -> c.get().uri(path + sep + "page=" + p + "&size=200").header("X-Correlation-Id", corr()).retrieve().body(JsonNode.class));
            if (body == null || !body.has("items") || body.get("items").isEmpty()) break;
            body.get("items").forEach(out::add);
            if (page + 1 >= body.path("totalPages").asInt(1)) break;
        }
        return out.size() > max ? out.subList(0, max) : out;
    }

    private Optional<JsonNode> getOptional(RestClient c, String owner, String path) {
        return call(owner, true, () -> {
            try {
                return Optional.ofNullable(c.get().uri(path).header("X-Correlation-Id", corr()).retrieve().body(JsonNode.class));
            } catch (HttpClientErrorException.NotFound e) {
                return Optional.<JsonNode>empty();
            }
        });
    }

    // ---- Grid
    @Override public List<JsonNode> listReservations(String status, int max) { return pages(grid, "grid", "/api/v1/reservations?status=" + status, max); }
    @Override public Optional<JsonNode> getReservation(UUID id) { return getOptional(grid, "grid", "/api/v1/reservations/" + id); }
    @Override public List<JsonNode> listFeeders(int max) { return pages(grid, "grid", "/api/v1/feeders", max); }
    @Override public JsonNode auditFeeder(UUID id) {
        return call("grid", true, () -> grid.get().uri("/api/v1/feeders/{id}/audit", id).header("X-Correlation-Id", corr()).retrieve().body(JsonNode.class));
    }
    @Override public void releaseReservation(UUID id, String reason) {
        call("grid", false, () -> {
            try {
                grid.delete().uri("/api/v1/reservations/{id}?reason={r}", id, reason).header("X-Correlation-Id", corr()).retrieve().toBodilessEntity();
            } catch (HttpClientErrorException.NotFound e) { /* already gone: the goal state */ }
            return null;
        });
    }

    // ---- Session
    @Override public Optional<JsonNode> getSession(UUID id) { return getOptional(session, "session", "/api/v1/sessions/" + id); }
    @Override public List<JsonNode> listActiveSessions(int max) { return pages(session, "session", "/api/v1/sessions?activeOnly=true", max); }
    @Override public void cancelSession(UUID id, String reason) {
        call("session", false, () -> {
            try {
                session.post().uri("/api/v1/sessions/{id}/cancel", id).header("X-Correlation-Id", corr()).contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .body(Map.of("reason", reason)).retrieve().toBodilessEntity();
            } catch (HttpClientErrorException.NotFound | HttpClientErrorException.Conflict e) { /* gone or already terminal: the goal state */ }
            return null;
        });
    }

    // ---- Station
    @Override public List<JsonNode> listClaims(String status, int max) { return pages(station, "station", "/api/v1/claims?status=" + status, max); }
    @Override public void releaseClaim(UUID chargerId, UUID sessionId) {
        call("station", false, () -> {
            station.delete().uri("/api/v1/chargers/{c}/claims/{s}", chargerId, sessionId).header("X-Correlation-Id", corr()).retrieve().toBodilessEntity();
            return null;
        });
    }
}
