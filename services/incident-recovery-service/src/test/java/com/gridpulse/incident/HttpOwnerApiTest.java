package com.gridpulse.incident;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.gridpulse.incident.OwnerApi.OwnerUnavailableException;
import com.gridpulse.incident.StubHttpServer.Response;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

/** The HTTP client layer against a real (stub) HTTP server: paging, 404 semantics, retries, timeouts, circuit breaker, repair calls. No containers. */
class HttpOwnerApiTest {
    StubHttpServer stub;
    HttpOwnerApi api;

    @BeforeEach
    void setUp() {
        stub = new StubHttpServer();
        var targets = new IncidentProperties.Targets(stub.url(), stub.url(), stub.url(), 300, 400);
        api = new HttpOwnerApi(RestClient.builder(), new IncidentProperties(null, null, null, null, null, null, targets));
    }

    @AfterEach
    void tearDown() { stub.close(); }

    @Test
    void listsAreFetchedPageByPageUntilTheLastPageAndRespectTheCap() {
        stub.handler = r -> {
            int page = Integer.parseInt(r.query().replaceAll(".*page=(\\d+).*", "$1"));
            String items = page == 0 ? "[{\"reservationId\":\"a\"},{\"reservationId\":\"b\"}]" : "[{\"reservationId\":\"c\"}]";
            return Response.ok("{\"items\":" + items + ",\"page\":" + page + ",\"size\":200,\"totalItems\":3,\"totalPages\":2}");
        };
        assertThat(api.listReservations("CONFIRMED", 100)).hasSize(3);
        assertThat(stub.requests.getFirst().path()).isEqualTo("/api/v1/reservations");
        assertThat(stub.requests.getFirst().query()).contains("status=CONFIRMED").contains("size=200");
        assertThat(api.listReservations("CONFIRMED", 2)).as("cap").hasSize(2);
    }

    @Test
    void notFoundOnAReadIsAnAnswerNotAFailure() {
        stub.handler = r -> Response.status(404);
        assertThat(api.getSession(UUID.randomUUID())).isEmpty();
        assertThat(api.getReservation(UUID.randomUUID())).isEmpty();
    }

    @Test
    void serverErrorsAreRetriedOnceThenReportedAsUnavailable() {
        stub.handler = r -> Response.status(503);
        assertThatThrownBy(() -> api.getSession(UUID.randomUUID())).isInstanceOf(OwnerUnavailableException.class);
        assertThat(stub.count.get()).as("one attempt + one retry").isEqualTo(2);
    }

    @Test
    void aTransientFailureIsHiddenByTheRetry() {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        stub.handler = r -> calls.incrementAndGet() == 1 ? Response.status(500) : Response.ok("{\"sessionId\":\"x\",\"status\":\"CHARGING\"}");
        assertThat(api.getSession(UUID.randomUUID())).isPresent();
    }

    @Test
    void slowOwnersTimeOutInsteadOfBlockingReconciliation() {
        stub.handler = r -> Response.slow(1500); // read timeout is 400 ms
        long t0 = System.nanoTime();
        assertThatThrownBy(() -> api.getSession(UUID.randomUUID())).isInstanceOf(OwnerUnavailableException.class);
        assertThat((System.nanoTime() - t0) / 1_000_000).as("bounded by 2 x read timeout, not by the server delay").isLessThan(1400);
    }

    @Test
    void circuitOpensAfterRepeatedFailuresAndFailsFast() {
        stub.handler = r -> Response.status(500);
        for (int i = 0; i < 6; i++) {
            assertThatThrownBy(() -> api.getReservation(UUID.randomUUID())).isInstanceOf(OwnerUnavailableException.class);
        }
        int before = stub.count.get();
        assertThatThrownBy(() -> api.getReservation(UUID.randomUUID())).isInstanceOf(OwnerUnavailableException.class).hasMessageContaining("circuit open");
        assertThat(stub.count.get()).as("no request reached the owner while the circuit is open").isEqualTo(before);
    }

    @Test
    void fourXxAnswersNeverOpenTheCircuit() {
        stub.handler = r -> Response.status(404);
        for (int i = 0; i < 40; i++) api.getSession(UUID.randomUUID());
        stub.handler = r -> Response.ok("{\"sessionId\":\"x\"}");
        assertThat(api.getSession(UUID.randomUUID())).isPresent();
    }

    @Test
    void repairCallsUseTheOwnersPublicEndpointsWithTheDocumentedShape() {
        stub.handler = r -> Response.status(204);
        UUID res = UUID.randomUUID(), ses = UUID.randomUUID(), ch = UUID.randomUUID();
        api.releaseReservation(res, "MANUAL_RECONCILIATION");
        api.releaseClaim(ch, ses);
        stub.handler = r -> Response.ok("{}");
        api.cancelSession(ses, "RECONCILIATION");
        var reqs = stub.requests;
        assertThat(reqs.get(0).method()).isEqualTo("DELETE");
        assertThat(reqs.get(0).path()).isEqualTo("/api/v1/reservations/" + res);
        assertThat(reqs.get(0).query()).isEqualTo("reason=MANUAL_RECONCILIATION");
        assertThat(reqs.get(1).method()).isEqualTo("DELETE");
        assertThat(reqs.get(1).path()).isEqualTo("/api/v1/chargers/" + ch + "/claims/" + ses);
        assertThat(reqs.get(2).method()).isEqualTo("POST");
        assertThat(reqs.get(2).path()).isEqualTo("/api/v1/sessions/" + ses + "/cancel");
        assertThat(reqs.get(2).body()).contains("\"reason\":\"RECONCILIATION\"");
        assertThat(reqs).allSatisfy(q -> assertThat(q.headers().keySet().stream().map(String::toLowerCase)).contains("x-correlation-id"));
    }

    @Test
    void repairsTreatAlreadyGoneAsSuccess() {
        stub.handler = r -> Response.status(404);
        api.releaseReservation(UUID.randomUUID(), "MANUAL_RECONCILIATION");
        stub.handler = r -> Response.status(409);
        api.cancelSession(UUID.randomUUID(), "RECONCILIATION");
    }

    @Test
    void repairsAreNeverRetriedBlindly() {
        stub.handler = r -> Response.status(500);
        assertThatThrownBy(() -> api.releaseClaim(UUID.randomUUID(), UUID.randomUUID())).isInstanceOf(OwnerUnavailableException.class);
        assertThat(stub.count.get()).isEqualTo(1);
    }
}
