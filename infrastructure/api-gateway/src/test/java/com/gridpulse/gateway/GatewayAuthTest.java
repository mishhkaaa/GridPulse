package com.gridpulse.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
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

/** Gateway authentication and authorization (ADR-0020) against throw-away backends: the ten cases of the rubric work item. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class GatewayAuthTest {
    static HttpServer backend;
    static int mgmtPort;
    static final AtomicReference<java.util.Map<String, String>> seen = new AtomicReference<>();

    @BeforeAll
    static void start() throws Exception {
        backend = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        backend.createContext("/", ex -> {
            var h = new java.util.HashMap<String, String>();
            ex.getRequestHeaders().forEach((k, v) -> h.put(k.toLowerCase(), v.get(0)));
            seen.set(h);
            var b = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        backend.start();
        try (var ss = new java.net.ServerSocket(0)) {
            mgmtPort = ss.getLocalPort();
        }
    }

    @AfterAll
    static void stop() {
        backend.stop(0);
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        var url = "http://127.0.0.1:" + backend.getAddress().getPort();
        r.add("management.server.port", () -> String.valueOf(mgmtPort));
        r.add("eureka.client.enabled", () -> "false");
        r.add("spring.cloud.discovery.enabled", () -> "false");
        for (var n : List.of("VEHICLE", "STATION", "GRID", "ALLOCATION", "SESSION", "METERING", "INCIDENT")) r.add("GATEWAY_URI_" + n, () -> url);
        r.add("gridpulse.security.jwt-secret", () -> TestTokens.SECRET);
        r.add("gridpulse.security.operator.password", () -> "op-test-pass");
        r.add("gridpulse.security.admin.password", () -> "admin-test-pass");
    }

    @Value("${local.server.port}")
    int port;

    WebTestClient c() {
        return WebTestClient.bindToServer().baseUrl("http://localhost:" + port).responseTimeout(java.time.Duration.ofSeconds(30)).build();
    }

    String login(String user, String pass) {
        var body = c().post().uri("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"username\":\"" + user + "\",\"password\":\"" + pass + "\"}")
                .exchange().expectStatus().isOk().expectBody(String.class).returnResult().getResponseBody();
        var m = java.util.regex.Pattern.compile("\"accessToken\":\"([^\"]+)\"").matcher(body);
        assertThat(m.find()).isTrue();
        return m.group(1);
    }

    // 1
    @Test
    void validCredentialsIssueAJwtWithRolesAndExpiry() {
        c().post().uri("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"username\":\"operator\",\"password\":\"op-test-pass\"}").exchange().expectStatus().isOk()
                .expectHeader().exists("X-Correlation-Id")
                .expectBody().jsonPath("$.tokenType").isEqualTo("Bearer").jsonPath("$.expiresInSec").isEqualTo(1800)
                .jsonPath("$.roles[0]").isEqualTo("OPERATOR").jsonPath("$.accessToken").isNotEmpty();
    }

    // 2
    @Test
    void invalidCredentialsAre401WithTheSameAnswerForUnknownUsersAndWrongPasswords() {
        for (var body : List.of("{\"username\":\"operator\",\"password\":\"nope\"}", "{\"username\":\"ghost\",\"password\":\"nope\"}")) {
            c().post().uri("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON).bodyValue(body).exchange()
                    .expectStatus().isUnauthorized().expectBody().jsonPath("$.code").isEqualTo("INVALID_CREDENTIALS");
        }
        c().post().uri("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON).bodyValue("{}").exchange().expectStatus().isBadRequest();
    }

    // 3
    @Test
    void aMissingTokenIs401WithAProblemBodyAndTheCorrelationId() {
        var mine = UUID.randomUUID().toString();
        c().get().uri("/api/v1/vehicles").header("X-Correlation-Id", mine).exchange().expectStatus().isUnauthorized()
                .expectHeader().valueEquals("WWW-Authenticate", "Bearer").expectHeader().valueEquals("X-Correlation-Id", mine)
                .expectHeader().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON)
                .expectBody().jsonPath("$.code").isEqualTo("UNAUTHENTICATED").jsonPath("$.correlationId").isEqualTo(mine);
    }

    // 4
    @Test
    void aMalformedTokenIs401() {
        c().get().uri("/api/v1/vehicles").header("Authorization", "Bearer not.a.jwt").exchange().expectStatus().isUnauthorized();
        c().get().uri("/api/v1/vehicles").header("Authorization", "Basic YWRtaW46YWRtaW4=").exchange().expectStatus().isUnauthorized();
    }

    // 5
    @Test
    void aTokenSignedWithAnotherKeyIs401() {
        var forged = TestTokens.token("another-secret-another-secret-another-secret", "gridpulse-gateway", "gridpulse-api",
                Instant.now().plusSeconds(600), List.of("ADMIN"));
        c().get().uri("/api/v1/vehicles").header("Authorization", "Bearer " + forged).exchange().expectStatus().isUnauthorized();
    }

    // 6 (+ wrong issuer / audience)
    @Test
    void expiredWrongIssuerAndWrongAudienceTokensAre401() {
        var expired = TestTokens.token(TestTokens.SECRET, "gridpulse-gateway", "gridpulse-api", Instant.now().minusSeconds(5), List.of("OPERATOR"));
        var issuer = TestTokens.token(TestTokens.SECRET, "someone-else", "gridpulse-api", Instant.now().plusSeconds(600), List.of("OPERATOR"));
        var audience = TestTokens.token(TestTokens.SECRET, "gridpulse-gateway", "other-api", Instant.now().plusSeconds(600), List.of("OPERATOR"));
        for (var t : List.of(expired, issuer, audience)) {
            c().get().uri("/api/v1/vehicles").header("Authorization", "Bearer " + t).exchange().expectStatus().isUnauthorized();
        }
    }

    // 7 (+ credentials and client-asserted identity never reach the business service)
    @Test
    void aValidTokenIsProxiedWithoutCredentialsOrClientIdentityHeaders() {
        var token = login("operator", "op-test-pass");
        c().get().uri("/api/v1/vehicles").header("Authorization", "Bearer " + token).header("X-User", "root").header("X-Roles", "ADMIN")
                .header("X-Admin-Token", "x").header("traceparent", "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01")
                .exchange().expectStatus().isOk().expectHeader().exists("X-Correlation-Id");
        var h = seen.get();
        assertThat(h).doesNotContainKeys("authorization", "x-user", "x-roles", "x-admin-token");
        assertThat(h.get("x-correlation-id")).isNotBlank();
        assertThat(h.get("traceparent")).contains("0af7651916cd43dd8448eb211c80319c");   // trace context survives (same trace id)
    }

    // 8
    @Test
    void anOperatorCannotUseAdministrativeEndpoints() {
        var t = login("operator", "op-test-pass");
        for (var path : List.of("/api/v1/dlq", "/api/v1/reconciliation/runs", "/api/v1/replays/x")) {
            c().get().uri(path).header("Authorization", "Bearer " + t).exchange().expectStatus().isForbidden()
                    .expectBody().jsonPath("$.code").isEqualTo("FORBIDDEN");
        }
        c().post().uri("/api/v1/stations/" + UUID.randomUUID() + "/offline").header("Authorization", "Bearer " + t).exchange().expectStatus().isForbidden();
        c().put().uri("/api/v1/feeders/" + UUID.randomUUID() + "/capacity").header("Authorization", "Bearer " + t)
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{}").exchange().expectStatus().isForbidden();
        // an operator token still works on a normal business route
        c().get().uri("/api/v1/sessions").header("Authorization", "Bearer " + t).exchange().expectStatus().isOk();
    }

    // 9
    @Test
    void anAdminCanUseAdministrativeEndpoints() {
        var t = login("admin", "admin-test-pass");
        c().get().uri("/api/v1/dlq").header("Authorization", "Bearer " + t).exchange().expectStatus().isOk();
        c().post().uri("/api/v1/stations/" + UUID.randomUUID() + "/offline").header("Authorization", "Bearer " + t).exchange().expectStatus().isOk();
    }

    @Test
    void theVerifyEndpointsBackTheFrontendProxy() {
        var op = login("operator", "op-test-pass");
        c().get().uri("/api/v1/auth/verify").exchange().expectStatus().isUnauthorized();
        c().get().uri("/api/v1/auth/verify").header("Authorization", "Bearer " + op).exchange().expectStatus().isNoContent();
        c().get().uri("/api/v1/auth/verify-admin").header("Authorization", "Bearer " + op).exchange().expectStatus().isForbidden();
        c().get().uri("/api/v1/auth/verify-admin").header("Authorization", "Bearer " + login("admin", "admin-test-pass")).exchange().expectStatus().isNoContent();
    }

    @Test
    void managementPortHealthNeedsNoTokenButThePublicPortDoes() {
        WebTestClient.bindToServer().baseUrl("http://localhost:" + mgmtPort).build().get().uri("/actuator/health/liveness").exchange().expectStatus().isOk();
        c().get().uri("/actuator/health/liveness").exchange().expectStatus().isUnauthorized();
    }

    @Test
    void healthLoginAndNothingElseArePublic() {
        c().get().uri("/actuator/env").exchange().expectStatus().isUnauthorized();
        c().get().uri("/internal/x").exchange().expectStatus().isUnauthorized();
    }
}
