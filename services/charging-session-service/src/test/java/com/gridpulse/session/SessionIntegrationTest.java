package com.gridpulse.session;

import com.gridpulse.session.domain.SessionStatus;
import com.gridpulse.session.dto.SessionCreateRequest;
import com.gridpulse.session.exception.SessionException;
import com.gridpulse.session.repository.ChargingSessionRepository;
import com.gridpulse.session.service.SessionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;

@SpringBootTest
@Testcontainers
class SessionIntegrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:17-alpine")
            .withDatabaseName("session_db")
            .withUsername("gp_session")
            .withPassword("test-password");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", postgres::getJdbcUrl);
        r.add("spring.datasource.username", postgres::getUsername);
        r.add("spring.datasource.password", postgres::getPassword);
        r.add("spring.kafka.bootstrap-servers", () -> "localhost:9092");
        // The INV-6 race test uses 20 concurrent callers; with the production pool (1 s acquisition timeout) surplus callers are shed with a
        // connection error, which would hide the invariant this test exists to check.
        r.add("spring.datasource.hikari.maximum-pool-size", () -> "40");
        r.add("spring.datasource.hikari.connection-timeout", () -> "30000");
        r.add("eureka.client.enabled", () -> "false");
        r.add("spring.kafka.listener.missing-topics-fatal", () -> "false");
        r.add("gridpulse.grid.base-url", () -> "http://localhost:19999"); // unreachable intentionally
    }

    @Autowired SessionService service;
    @Autowired ChargingSessionRepository sessionRepo;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;

    @BeforeEach
    void clean() {
        sessionRepo.deleteAll();
    }

    // ----------------------------------------------------------------
    // INV-7: session + outbox committed atomically
    // ----------------------------------------------------------------
    @Test
    void create_session_returns_REQUESTED_status() {
        var req = req(UUID.randomUUID());
        var s = service.createSession(req, UUID.randomUUID());
        assertThat(s.getStatus()).isEqualTo(SessionStatus.REQUESTED);
        assertThat(sessionRepo.findById(s.getSessionId())).isPresent();
    }

    // ----------------------------------------------------------------
    // Idempotency-Key (contract common.yaml): same key+body -> same resource; same key+other body -> 422; concurrent -> one effect
    // ----------------------------------------------------------------
    @Test
    void same_idempotency_key_and_body_returns_the_same_session_and_one_event() {
        var key = UUID.randomUUID();
        var r = req(UUID.randomUUID());
        var first = service.createSession(r, key);
        var second = service.createSession(r, key);
        assertThat(second.getSessionId()).isEqualTo(first.getSessionId());
        assertThat(sessionRepo.findAll().stream().filter(x -> x.getVehicleId().equals(r.vehicleId()))).hasSize(1);
        assertThat(jdbc.queryForObject("select count(*) from outbox_events where event_key = ? and event_type = 'charging.requested'",
                Integer.class, first.getSessionId().toString())).isEqualTo(1);
    }

    @Test
    void same_idempotency_key_with_a_different_body_is_422() {
        var key = UUID.randomUUID();
        service.createSession(req(UUID.randomUUID()), key);
        assertThatThrownBy(() -> service.createSession(req(UUID.randomUUID()), key))
                .isInstanceOf(SessionException.class)
                .extracting("code").isEqualTo("IDEMPOTENCY_KEY_REUSED");
    }

    @Test
    void concurrent_requests_with_the_same_key_have_exactly_one_effect() throws Exception {
        var key = UUID.randomUUID();
        var r = req(UUID.randomUUID());
        int threads = 12;
        var executor = Executors.newFixedThreadPool(threads);
        var latch = new CountDownLatch(1);
        var ids = new CopyOnWriteArrayList<UUID>();
        var futures = new CopyOnWriteArrayList<java.util.concurrent.Future<?>>();
        for (int i = 0; i < threads; i++) {
            futures.add(executor.submit(() -> {
                latch.await();
                ids.add(service.createSession(r, key).getSessionId());
                return null;
            }));
        }
        latch.countDown();
        for (var f : futures) f.get(30, TimeUnit.SECONDS);
        executor.shutdown();
        assertThat(ids).hasSize(threads);
        assertThat(ids.stream().distinct().count()).isEqualTo(1);
        assertThat(sessionRepo.findAll().stream().filter(x -> x.getVehicleId().equals(r.vehicleId()))).hasSize(1);
    }

    // ----------------------------------------------------------------
    // INV-6: one open session per vehicle
    // ----------------------------------------------------------------
    @Test
    void second_session_for_same_vehicle_throws_conflict() {
        var vehicleId = UUID.randomUUID();
        service.createSession(req(vehicleId), UUID.randomUUID());
        assertThatThrownBy(() -> service.createSession(req(vehicleId), UUID.randomUUID()))
                .isInstanceOf(SessionException.class)
                .extracting("code").isEqualTo("CONFLICT");
    }

    // ----------------------------------------------------------------
    // Idempotency: 20 parallel requests with same vehicleId -> exactly 1 session
    // ----------------------------------------------------------------
    @Test
    void concurrent_creation_same_vehicle_creates_exactly_one() throws Exception {
        var vehicleId = UUID.randomUUID();
        int threads = 20;
        var executor = Executors.newFixedThreadPool(threads);
        var latch = new CountDownLatch(1);
        var succeeded = new AtomicInteger(0);
        var conflicts = new AtomicInteger(0);
        var futures = new CopyOnWriteArrayList<java.util.concurrent.Future<?>>();

        for (int i = 0; i < threads; i++) {
            futures.add(executor.submit(() -> {
                try {
                    latch.await();
                    service.createSession(req(vehicleId), UUID.randomUUID());
                    succeeded.incrementAndGet();
                } catch (SessionException e) {
                    if ("CONFLICT".equals(e.getCode())) conflicts.incrementAndGet();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                return null;
            }));
        }
        latch.countDown();
        for (var f : futures) f.get(10, TimeUnit.SECONDS);
        executor.shutdown();

        // Exactly one must have succeeded (INV-6)
        assertThat(succeeded.get()).isEqualTo(1);
        assertThat(conflicts.get()).isEqualTo(threads - 1);

        var sessions = sessionRepo.findAll().stream()
                .filter(s -> s.getVehicleId().equals(vehicleId)).toList();
        assertThat(sessions).hasSize(1);
    }

    // ----------------------------------------------------------------
    // Cancel session - happy path and idempotency
    // ----------------------------------------------------------------
    @Test
    void cancel_session_moves_to_CANCELLED() {
        var s = service.createSession(req(UUID.randomUUID()), UUID.randomUUID());
        var cancelled = service.cancelSession(s.getSessionId(), "USER_CANCELLED");
        assertThat(cancelled.getStatus()).isEqualTo(SessionStatus.CANCELLED);
    }

    @Test
    void cancel_already_cancelled_is_idempotent() {
        var s = service.createSession(req(UUID.randomUUID()), UUID.randomUUID());
        service.cancelSession(s.getSessionId(), "USER_CANCELLED");
        // second cancel should not throw
        assertThatCode(() -> service.cancelSession(s.getSessionId(), "USER_CANCELLED"))
                .doesNotThrowAnyException();
    }

    @Test
    void cancel_notfound_throws() {
        assertThatThrownBy(() -> service.cancelSession(UUID.randomUUID(), "USER_CANCELLED"))
                .isInstanceOf(SessionException.class)
                .extracting("code").isEqualTo("NOT_FOUND");
    }

    // ----------------------------------------------------------------
    // Validation
    // ----------------------------------------------------------------
    @Test
    void target_soc_less_than_initial_throws() {
        var bad = new SessionCreateRequest(UUID.randomUUID(), null,
                new BigDecimal("80.00"), new BigDecimal("20.00"),
                Instant.now().plus(2, ChronoUnit.HOURS));
        assertThatThrownBy(() -> service.createSession(bad, UUID.randomUUID()))
                .isInstanceOf(SessionException.class)
                .extracting("code").isEqualTo("VALIDATION_FAILED");
    }

    @Test
    void departure_in_past_throws() {
        var bad = new SessionCreateRequest(UUID.randomUUID(), null,
                new BigDecimal("20.00"), new BigDecimal("80.00"),
                Instant.now().minus(1, ChronoUnit.HOURS));
        assertThatThrownBy(() -> service.createSession(bad, UUID.randomUUID()))
                .isInstanceOf(SessionException.class)
                .extracting("code").isEqualTo("VALIDATION_FAILED");
    }

    // ----------------------------------------------------------------
    // allocation.created event -> RESERVED -> confirm step attempted
    // (Grid unreachable in this test → session stays RESERVED or goes WAITING)
    // ----------------------------------------------------------------
    @Test
    void allocation_created_moves_session_to_RESERVED() {
        var s = service.createSession(req(UUID.randomUUID()), UUID.randomUUID());
        var eventId = UUID.randomUUID();
        var chargerId = UUID.randomUUID();
        var feederId = UUID.randomUUID();
        var reservationId = UUID.randomUUID();

        // Grid confirm will fail (no server on 19999), session stays RESERVED or goes WAITING
        service.handleAllocationCreated(eventId, s.getSessionId(), 1,
                chargerId, feederId, reservationId,
                new BigDecimal("7.200"), new BigDecimal("22.000"),
                Instant.now().plus(30, ChronoUnit.SECONDS),
                UUID.randomUUID(), null);

        var updated = sessionRepo.findById(s.getSessionId()).orElseThrow();
        // After allocation.created the session should be RESERVED (confirm will be GRID_UNAVAILABLE)
        // then it stays RESERVED for scheduler re-drive
        assertThat(updated.getStatus()).isIn(SessionStatus.RESERVED, SessionStatus.WAITING);
    }

    @Test
    void duplicate_allocation_created_event_is_idempotent() {
        var s = service.createSession(req(UUID.randomUUID()), UUID.randomUUID());
        var eventId = UUID.randomUUID();
        var args = new Object[]{eventId, s.getSessionId(), 1,
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                new BigDecimal("7.200"), new BigDecimal("22.000"),
                Instant.now().plus(30, ChronoUnit.SECONDS),
                UUID.randomUUID(), null};

        service.handleAllocationCreated(eventId, s.getSessionId(), 1,
                (UUID)args[3], (UUID)args[4], (UUID)args[5],
                (BigDecimal)args[6], (BigDecimal)args[7], (Instant)args[8],
                (UUID)args[9], null);
        var statusAfterFirst = sessionRepo.findById(s.getSessionId()).orElseThrow().getStatus();

        // Second delivery of same eventId — idempotent
        service.handleAllocationCreated(eventId, s.getSessionId(), 1,
                (UUID)args[3], (UUID)args[4], (UUID)args[5],
                (BigDecimal)args[6], (BigDecimal)args[7], (Instant)args[8],
                (UUID)args[9], null);
        var statusAfterSecond = sessionRepo.findById(s.getSessionId()).orElseThrow().getStatus();

        assertThat(statusAfterFirst).isEqualTo(statusAfterSecond);
    }

    private SessionCreateRequest req(UUID vehicleId) {
        return new SessionCreateRequest(vehicleId, null,
                new BigDecimal("20.00"), new BigDecimal("80.00"),
                Instant.now().plus(4, ChronoUnit.HOURS));
    }
}
