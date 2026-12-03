package com.gridpulse.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;

/**
 * Gateway behaviour against throw-away local backends (no Eureka, no Redis: the rate limiter fails open without Redis, which is itself a tested design property).
 * Routes are pointed at direct URLs through GATEWAY_URI_* (the documented local fallback).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class GatewayRoutingTest {
    static HttpServer vehicle, incident;
    static final AtomicReference<String> vehicleSawCorrelation = new AtomicReference<>();
    static final AtomicReference<String> incidentSawPath = new AtomicReference<>();
    static int deadPort;

    @BeforeAll
    static void backends() throws Exception {
        vehicle = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        vehicle.createContext("/", ex -> {
            vehicleSawCorrelation.set(ex.getRequestHeaders().getFirst("X-Correlation-Id"));
            reply(ex, 200, "{\"from\":\"vehicle\",\"path\":\"" + ex.getRequestURI().getPath() + "\"}");
        });
        vehicle.start();
        incident = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        incident.createContext("/", ex -> {
            incidentSawPath.set(ex.getRequestURI().getPath());
            reply(ex, 200, "{\"from\":\"incident\"}");
        });
        incident.start();
        try (var s = new ServerSocket(0)) {
            deadPort = s.getLocalPort();   // nothing listens here: a "service that is down"
        }
    }

    @AfterAll
    static void stop() {
        vehicle.stop(0);
        incident.stop(0);
    }

    static void reply(com.sun.net.httpserver.HttpExchange ex, int status, String body) throws java.io.IOException {
        var b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, b.length);
        ex.getResponseBody().write(b);
        ex.close();
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("eureka.client.enabled", () -> "false");
        r.add("spring.cloud.discovery.enabled", () -> "false");
        r.add("GATEWAY_URI_VEHICLE", () -> "http://127.0.0.1:" + vehicle.getAddress().getPort());
        r.add("GATEWAY_URI_INCIDENT", () -> "http://127.0.0.1:" + incident.getAddress().getPort());
        r.add("GATEWAY_URI_STATION", () -> "http://127.0.0.1:" + deadPort);
        r.add("gridpulse.security.jwt-secret", () -> TestTokens.SECRET);
        r.add("gridpulse.security.operator.password", () -> "op-test-pass");
        r.add("gridpulse.security.admin.password", () -> "admin-test-pass");
    }

    @Value("${local.server.port}")
    int port;

    WebTestClient client() {
        return WebTestClient.bindToServer().baseUrl("http://localhost:" + port).responseTimeout(java.time.Duration.ofSeconds(30))
                .defaultHeader("Authorization", "Bearer " + adminToken()).build();
    }

    String adminToken() {
        var body = WebTestClient.bindToServer().baseUrl("http://localhost:" + port).build().post().uri("/api/v1/auth/login")
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{\"username\":\"admin\",\"password\":\"admin-test-pass\"}")
                .exchange().expectStatus().isOk().expectBody(String.class).returnResult().getResponseBody();
        var m = java.util.regex.Pattern.compile("\"accessToken\":\"([^\"]+)\"").matcher(body);
        assertThat(m.find()).isTrue();
        return m.group(1);
    }

    @Test
    void routesAnApiPathToItsServiceAndGeneratesACorrelationId() {
        var result = client().get().uri("/api/v1/vehicles/abc").exchange().expectStatus().isOk()
                .expectHeader().exists("X-Correlation-Id").expectBody(String.class).returnResult();
        assertThat(result.getResponseBody()).contains("\"from\":\"vehicle\"").contains("/api/v1/vehicles/abc");
        var id = result.getResponseHeaders().getFirst("X-Correlation-Id");
        assertThat(UUID.fromString(id)).isNotNull();
        assertThat(vehicleSawCorrelation.get()).isEqualTo(id);   // the backend received the same id
    }

    @Test
    void aClientSuppliedUuidCorrelationIdIsKeptAndAnInvalidOneIsReplaced() {
        var mine = UUID.randomUUID().toString();
        client().get().uri("/api/v1/vehicles").header("X-Correlation-Id", mine).exchange()
                .expectHeader().valueEquals("X-Correlation-Id", mine);
        var replaced = client().get().uri("/api/v1/vehicles").header("X-Correlation-Id", "not-a-uuid").exchange()
                .returnResult(String.class).getResponseHeaders().getFirst("X-Correlation-Id");
        assertThat(replaced).isNotEqualTo("not-a-uuid");
        assertThat(UUID.fromString(replaced)).isNotNull();
    }

    @Test
    void aDownServiceIsAControlled503ProblemNotAStackTrace() {
        client().get().uri("/api/v1/stations").exchange().expectStatus().isEqualTo(503)
                .expectHeader().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON)
                .expectBody().jsonPath("$.code").isEqualTo("SERVICE_UNAVAILABLE").jsonPath("$.status").isEqualTo(503);
    }

    @Test
    void internalPathsAreNeverRoutedAndAnAdminTokenReachesTheOperatorEndpoints() {
        client().get().uri("/api/v1/dlq").exchange().expectStatus().isOk();
        assertThat(incidentSawPath.get()).isEqualTo("/api/v1/dlq");
        // not routed -> 404 problem, never proxied (actuator of the services, arbitrary paths)
        client().get().uri("/actuator/env").exchange().expectStatus().isNotFound();
        client().get().uri("/internal/anything").exchange().expectStatus().isNotFound()
                .expectBody().jsonPath("$.code").isEqualTo("NOT_FOUND");
    }

    @Test
    void everyKindOfUnreachableBackendIsA503NotA502() {
        assertThat(GatewayErrors.unreachable(new RuntimeException(new java.net.NoRouteToHostException("No route to host")))).isTrue();
        assertThat(GatewayErrors.unreachable(new RuntimeException(new java.net.ConnectException("refused")))).isTrue();
        assertThat(GatewayErrors.unreachable(new RuntimeException(new java.net.UnknownHostException("gone")))).isTrue();
        assertThat(GatewayErrors.unreachable(new RuntimeException(new java.io.IOException("Connection reset by peer")))).isTrue();
        assertThat(GatewayErrors.unreachable(new IllegalStateException("some other bug"))).isFalse();
    }
}
