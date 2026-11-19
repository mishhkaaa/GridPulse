package com.gridpulse.allocation.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * Contract tests of Allocation's two REST clients against a local HTTP server that answers EXACTLY what the approved OpenAPI contracts specify
 * (docs/contracts/openapi/station-service.yaml and grid-capacity-service.yaml). No Spring context, no containers.
 * Regression coverage for defects found in the first real integration run:
 *  - Station claim responses have no claimId (parsing one turned every claim into STATION_UNAVAILABLE);
 *  - RestTemplate (Spring Framework 7, Jackson 3 converters) cannot deserialize the Jackson 2 JsonNode type;
 *  - a 409 CHARGER_UNAVAILABLE must reach AllocationService as ChargerConflictException so the next candidate charger is tried.
 */
class ClientContractTest {
    HttpServer server;
    final AtomicReference<String> lastPath = new AtomicReference<>();
    final AtomicReference<String> lastBody = new AtomicReference<>();
    volatile int status = 201;
    volatile String body = "{}";

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            lastPath.set(ex.getRequestMethod() + " " + ex.getRequestURI());
            lastBody.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] out = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", status >= 400 ? "application/problem+json" : "application/json");
            ex.sendResponseHeaders(status, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        server.start();
    }

    @AfterEach
    void stop() { server.stop(0); }

    String url() { return "http://127.0.0.1:" + server.getAddress().getPort(); }

    StationClient station() {
        var c = new StationClient();
        ReflectionTestUtils.setField(c, "baseUrl", url());
        return c;
    }

    GridCapacityClient grid() {
        var c = new GridCapacityClient(new ObjectMapper());
        ReflectionTestUtils.setField(c, "baseUrl", url());
        return c;
    }

    @Test
    void claimParsesTheContractResponseWhichHasNoClaimId() {
        UUID charger = UUID.randomUUID(), session = UUID.randomUUID();
        status = 201;
        body = "{\"chargerId\":\"" + charger + "\",\"sessionId\":\"" + session + "\",\"status\":\"HELD\",\"expiresAt\":\"2026-11-18T19:00:00Z\",\"createdAt\":\"2026-11-18T18:59:00Z\"}";
        var r = station().claim(charger, session);
        assertThat(r.chargerId()).isEqualTo(charger);
        assertThat(r.sessionId()).isEqualTo(session);
        assertThat(r.status()).isEqualTo("HELD");
        assertThat(lastPath.get()).isEqualTo("POST /api/v1/chargers/" + charger + "/claims");
        assertThat(lastBody.get()).contains("\"sessionId\":\"" + session + "\"");
    }

    @Test
    void anExistingIdempotentClaimAnswersOkAndIsAccepted() {
        UUID charger = UUID.randomUUID(), session = UUID.randomUUID();
        status = 200;
        body = "{\"chargerId\":\"" + charger + "\",\"sessionId\":\"" + session + "\",\"status\":\"CONFIRMED\",\"createdAt\":\"2026-11-18T18:59:00Z\"}";
        assertThat(station().claim(charger, session).status()).isEqualTo("CONFIRMED");
    }

    @Test
    void aTakenChargerIsAConflictNotAnOutage() {
        status = 409;
        body = "{\"type\":\"urn:gridpulse:error:charger-unavailable\",\"title\":\"Charger unavailable\",\"status\":409,\"code\":\"CHARGER_UNAVAILABLE\"}";
        assertThatThrownBy(() -> station().claim(UUID.randomUUID(), UUID.randomUUID())).isInstanceOf(StationClient.ChargerConflictException.class);
    }

    @Test
    void theConflictFallbackRethrowsTheConflictUnchangedWhileOtherFailuresBecomeUnavailable() {
        var conflict = new StationClient.ChargerConflictException("taken");
        assertThatThrownBy(() -> station().claimFallback(UUID.randomUUID(), UUID.randomUUID(), conflict)).isSameAs(conflict);
        assertThatThrownBy(() -> station().claimFallback(UUID.randomUUID(), UUID.randomUUID(), new RuntimeException("circuit open")))
                .isInstanceOf(StationClient.StationUnavailableException.class);
    }

    @Test
    void reserveParsesTheContractReservation() {
        UUID res = UUID.randomUUID(), req = UUID.randomUUID(), feeder = UUID.randomUUID(), session = UUID.randomUUID();
        status = 201;
        body = "{\"reservationId\":\"" + res + "\",\"requestId\":\"" + req + "\",\"sessionId\":\"" + session + "\",\"feederId\":\"" + feeder
                + "\",\"grantedKw\":6.633,\"minKw\":1.4,\"priority\":30,\"status\":\"HELD\",\"releaseReason\":null,\"expiresAt\":\"2026-11-18T19:00:30Z\","
                + "\"confirmedAt\":null,\"createdAt\":\"2026-11-18T19:00:00Z\"}";
        var r = grid().reserve(req, session, feeder, new BigDecimal("7.2"), new BigDecimal("1.4"), 30, 30);
        assertThat(r.reservationId()).isEqualTo(res);
        assertThat(r.grantedKw()).isEqualByComparingTo("6.633");
        assertThat(r.status()).isEqualTo("HELD");
        assertThat(lastPath.get()).isEqualTo("POST /api/v1/reservations");
        assertThat(lastBody.get()).contains("\"requestId\":\"" + req + "\"").contains("\"minKw\"").contains("\"ttlSec\":30");
    }

    @Test
    void insufficientCapacityIsAnAnswerNotAFailure() {
        status = 409;
        body = "{\"type\":\"urn:gridpulse:error:insufficient-capacity\",\"title\":\"x\",\"status\":409,\"code\":\"INSUFFICIENT_CAPACITY\"}";
        assertThat(grid().reserve(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), BigDecimal.TEN, BigDecimal.ONE, 30, 30)).isNull();
    }
}
