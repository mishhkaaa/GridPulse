package com.gridpulse.grid;

import com.gridpulse.grid.domain.Feeder;
import com.gridpulse.grid.dto.ReservationCreateRequest;
import com.gridpulse.grid.exception.GridCapacityException;
import com.gridpulse.grid.repository.CapacityChangeRepository;
import com.gridpulse.grid.repository.FeederRepository;
import com.gridpulse.grid.repository.ReservationRepository;
import com.gridpulse.grid.service.GridCapacityService;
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
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;

/**
 * Integration tests for the reservation protocol.
 * TC-G-01: Concurrency — sum(HELD+CONFIRMED) never exceeds capacity.
 * TC-G-02: Same requestId 50x concurrently -> exactly one reservation.
 * TC-G-05: Curtailment respects minKw.
 * TC-G-06: Release is idempotent; only one released event.
 * TC-G-09: DB CHECK rejects a hand-written over-commit.
 */
@SpringBootTest
@Testcontainers
class ReservationProtocolTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:17-alpine")
            .withDatabaseName("grid_db")
            .withUsername("gp_grid")
            .withPassword("test-password");

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.kafka.bootstrap-servers", () -> "localhost:9092");
        registry.add("eureka.client.enabled", () -> "false");
        // TC-G-01 puts 100 callers on one feeder row lock at once. With the production pool (20 connections, 1 s acquisition timeout) the surplus
        // callers are shed with a connection error - correct behaviour in production, but it would stop this test from exercising 100 lock waiters.
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "120");
        registry.add("spring.datasource.hikari.connection-timeout", () -> "30000");
        registry.add("spring.kafka.listener.missing-topics-fatal", () -> "false");
    }

    @Autowired GridCapacityService service;
    @Autowired FeederRepository feederRepo;
    @Autowired ReservationRepository reservationRepo;
    @Autowired CapacityChangeRepository capacityChangeRepo;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;

    UUID feederId;

    @BeforeEach
    void setup() {
        capacityChangeRepo.deleteAll();   // child rows first (capacity_changes -> feeders foreign key)
        reservationRepo.deleteAll();
        feederRepo.deleteAll();
        feederId = UUID.randomUUID();
        feederRepo.save(Feeder.create(feederId, "Test Feeder " + feederId, new BigDecimal("100.000")));
    }

    // ----------------------------------------------------------------
    // TC-G-01: 100 concurrent requests on one 100kW feeder
    // ----------------------------------------------------------------
    @Test
    void tc_g01_concurrent_reservations_never_exceed_capacity() throws Exception {
        int threads = 100;
        var executor = Executors.newFixedThreadPool(threads);
        var latch = new CountDownLatch(1);
        var succeeded = new AtomicInteger(0);
        var rejected = new AtomicInteger(0);
        var futures = new java.util.ArrayList<Future<?>>();

        for (int i = 0; i < threads; i++) {
            final var reqId = UUID.randomUUID();
            final var sessionId = UUID.randomUUID();
            futures.add(executor.submit(() -> {
                try {
                    latch.await();
                    var req = new ReservationCreateRequest(reqId, sessionId, feederId,
                            new BigDecimal("3.700"), new BigDecimal("1.800"), 50, 30);
                    service.createReservation(req);
                    succeeded.incrementAndGet();
                } catch (GridCapacityException e) {
                    if ("INSUFFICIENT_CAPACITY".equals(e.getCode())) {
                        rejected.incrementAndGet();
                    } else {
                        throw new RuntimeException(e);
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                return null;
            }));
        }

        latch.countDown();
        for (var f : futures) f.get(10, TimeUnit.SECONDS);
        executor.shutdown();
        executor.awaitTermination(5, TimeUnit.SECONDS);

        var audit = service.auditFeeder(feederId);
        assertThat(audit.consistent()).isTrue();
        assertThat(audit.recomputedCommittedKw()).isLessThanOrEqualTo(new BigDecimal("100.000"));
        assertThat(succeeded.get() + rejected.get()).isEqualTo(threads);
        assertThat(succeeded.get()).isLessThanOrEqualTo(27); // floor(100/3.7)=27
    }

    // ----------------------------------------------------------------
    // TC-G-02: Same requestId submitted 50 times concurrently -> exactly 1 reservation
    // ----------------------------------------------------------------
    @Test
    void tc_g02_same_request_id_idempotent() throws Exception {
        var sharedRequestId = UUID.randomUUID();
        var sharedSessionId = UUID.randomUUID();

        int threads = 50;
        var executor = Executors.newFixedThreadPool(threads);
        var latch = new CountDownLatch(1);
        var futures = new java.util.ArrayList<Future<?>>();

        for (int i = 0; i < threads; i++) {
            futures.add(executor.submit(() -> {
                try {
                    latch.await();
                    var req = new ReservationCreateRequest(sharedRequestId, sharedSessionId, feederId,
                            new BigDecimal("10.000"), new BigDecimal("5.000"), 50, 30);
                    service.createReservation(req);
                } catch (Exception ignored) {
                }
                return null;
            }));
        }

        latch.countDown();
        for (var f : futures) f.get(10, TimeUnit.SECONDS);
        executor.shutdown();
        executor.awaitTermination(5, TimeUnit.SECONDS);

        var reservations = reservationRepo.findAll().stream()
                .filter(r -> r.getRequestId().equals(sharedRequestId))
                .toList();
        assertThat(reservations).hasSize(1);
        assertThat(service.auditFeeder(feederId).consistent()).isTrue();
    }

    // ----------------------------------------------------------------
    // TC-G-05: Curtailment respects minKw, then releases lowest priority
    // ----------------------------------------------------------------
    @Test
    void tc_g05_curtailment_respects_min_kw() {
        var req1 = new ReservationCreateRequest(UUID.randomUUID(), UUID.randomUUID(), feederId,
                new BigDecimal("50.000"), new BigDecimal("20.000"), 90, 30);
        service.createReservation(req1);

        var req2 = new ReservationCreateRequest(UUID.randomUUID(), UUID.randomUUID(), feederId,
                new BigDecimal("40.000"), new BigDecimal("10.000"), 30, 30);
        service.createReservation(req2);

        // Confirm both so they don't expire
        for (var r : reservationRepo.findAll()) {
            service.confirmReservation(r.getReservationId());
        }

        // Reduce to 60kW (committed=90kW -> curtailment needed)
        var changeReq = new com.gridpulse.grid.dto.CapacityChangeRequest(
                new BigDecimal("60.000"), "TRANSFORMER_DERATE", null);
        var result = service.setFeederCapacity(feederId, changeReq);

        assertThat(result.curtailmentApplied()).isTrue();
        var audit = service.auditFeeder(feederId);
        assertThat(audit.consistent()).isTrue();
        assertThat(audit.recomputedCommittedKw()).isLessThanOrEqualTo(new BigDecimal("60.000"));
    }

    // ----------------------------------------------------------------
    // TC-G-06: Release is idempotent
    // ----------------------------------------------------------------
    @Test
    void tc_g06_release_is_idempotent() {
        var req = new ReservationCreateRequest(UUID.randomUUID(), UUID.randomUUID(), feederId,
                new BigDecimal("10.000"), new BigDecimal("5.000"), 50, 30);
        var result = service.createReservation(req);
        var reservationId = result.reservation().reservationId();

        assertThat(service.releaseReservation(reservationId, "SESSION_ENDED")).isTrue();
        assertThat(service.releaseReservation(reservationId, "SESSION_ENDED")).isFalse(); // no-op

        var audit = service.auditFeeder(feederId);
        assertThat(audit.recomputedCommittedKw()).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(audit.consistent()).isTrue();
    }

    // ----------------------------------------------------------------
    // TC-G-09: DB CHECK constraint rejects hand-written over-commit
    // ----------------------------------------------------------------
    @Test
    void tc_g09_db_check_rejects_over_commit() {
        var feeder = feederRepo.findById(feederId).orElseThrow();
        feeder.addReserved(new BigDecimal("200.000")); // exceeds 100kW capacity
        assertThatThrownBy(() -> feederRepo.saveAndFlush(feeder))
                .isInstanceOf(Exception.class);
    }

    // ----------------------------------------------------------------
    // Grant arithmetic
    // ----------------------------------------------------------------
    @Test
    void grant_is_min_of_requested_and_available() {
        // Fill 90kW
        for (int i = 0; i < 9; i++) {
            service.createReservation(new ReservationCreateRequest(
                    UUID.randomUUID(), UUID.randomUUID(), feederId,
                    new BigDecimal("10.000"), new BigDecimal("3.000"), 50, 30));
        }
        // Request 20kW when only 10kW available — should grant exactly 10kW (>= minKw 3kW)
        var req = new ReservationCreateRequest(UUID.randomUUID(), UUID.randomUUID(), feederId,
                new BigDecimal("20.000"), new BigDecimal("3.000"), 50, 30);
        var result = service.createReservation(req);
        assertThat(result.reservation().grantedKw()).isEqualByComparingTo(new BigDecimal("10.000"));
        assertThat(result.created()).isTrue();
    }

    @Test
    void insufficient_capacity_when_granted_below_min() {
        // Fill 98kW
        for (int i = 0; i < 49; i++) {
            service.createReservation(new ReservationCreateRequest(
                    UUID.randomUUID(), UUID.randomUUID(), feederId,
                    new BigDecimal("2.000"), new BigDecimal("1.000"), 50, 30));
        }
        // 2kW available, minKw=3kW -> should reject
        var req = new ReservationCreateRequest(UUID.randomUUID(), UUID.randomUUID(), feederId,
                new BigDecimal("5.000"), new BigDecimal("3.000"), 50, 30);
        assertThatThrownBy(() -> service.createReservation(req))
                .isInstanceOf(GridCapacityException.class)
                .extracting("code").isEqualTo("INSUFFICIENT_CAPACITY");
    }

    // ----------------------------------------------------------------
    // TC-G-03: a reservation that is past its TTL can never be CONFIRMED, even if the sweeper has not run yet
    // ----------------------------------------------------------------
    @Test
    void tc_g03_confirm_after_expiry_is_refused_and_releases_the_capacity() {
        var req = new ReservationCreateRequest(UUID.randomUUID(), UUID.randomUUID(), feederId,
                new BigDecimal("10.000"), new BigDecimal("5.000"), 50, 30);
        var created = service.createReservation(req).reservation();
        // simulate "expired a second ago, sweeper has not run": the confirm itself must re-check expiry
        jdbc.update("UPDATE reservations SET expires_at = now() - interval '1 second' WHERE reservation_id = ?", created.reservationId());

        assertThatThrownBy(() -> service.confirmReservation(created.reservationId()))
                .isInstanceOf(GridCapacityException.class)
                .satisfies(e -> assertThat(((GridCapacityException) e).getCode()).isEqualTo("RESERVATION_EXPIRED"));

        var after = service.getReservation(created.reservationId());
        assertThat(after.status()).isEqualTo("RELEASED");
        assertThat(after.releaseReason()).isEqualTo("EXPIRED");
        var audit = service.auditFeeder(feederId);
        assertThat(audit.consistent()).isTrue();
        assertThat(audit.recomputedCommittedKw()).isEqualByComparingTo("0");
    }

    // ----------------------------------------------------------------
    // TC-G-07: replaying the requestId of an expired reservation returns the RELEASED row, never a second grant
    // ----------------------------------------------------------------
    @Test
    void tc_g07_replay_of_request_id_after_expiry_returns_the_released_reservation() {
        var req = new ReservationCreateRequest(UUID.randomUUID(), UUID.randomUUID(), feederId,
                new BigDecimal("10.000"), new BigDecimal("5.000"), 50, 30);
        var first = service.createReservation(req);
        assertThat(first.created()).isTrue();
        jdbc.update("UPDATE reservations SET expires_at = now() - interval '1 second' WHERE reservation_id = ?", first.reservation().reservationId());
        try { service.confirmReservation(first.reservation().reservationId()); } catch (GridCapacityException expected) { /* releases it as EXPIRED */ }

        var replay = service.createReservation(req);   // same requestId
        assertThat(replay.created()).isFalse();
        assertThat(replay.reservation().reservationId()).isEqualTo(first.reservation().reservationId());
        assertThat(replay.reservation().status()).isEqualTo("RELEASED");
        assertThat(reservationRepo.findAll().stream().filter(r -> r.getRequestId().equals(req.requestId())).count()).isEqualTo(1);
        assertThat(service.auditFeeder(feederId).recomputedCommittedKw()).isEqualByComparingTo("0");
    }

    // ----------------------------------------------------------------
    // TC-G-04: capacity reduction racing against concurrent reservations; INV-1 must hold at EVERY observation, not just at the end
    // ----------------------------------------------------------------
    @Test
    void tc_g04_capacity_reduction_concurrent_with_reservations_never_breaks_the_limit() throws Exception {
        int creators = 40;
        var executor = Executors.newFixedThreadPool(creators + 2);
        var go = new CountDownLatch(1);
        var stop = new java.util.concurrent.atomic.AtomicBoolean(false);
        var violations = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var samples = new AtomicInteger();

        // Sampler: ONE SQL statement = one consistent snapshot of the counter, the capacity and the recomputed sum.
        var sampler = executor.submit(() -> {
            while (!stop.get()) {
                var row = jdbc.queryForMap("""
                        SELECT f.capacity_kw AS cap, f.reserved_kw AS counter,
                               (SELECT COALESCE(SUM(granted_kw), 0) FROM reservations r WHERE r.feeder_id = f.feeder_id AND r.status IN ('HELD','CONFIRMED')) AS recomputed
                        FROM feeders f WHERE f.feeder_id = ?""", feederId);
                var cap = (BigDecimal) row.get("cap");
                var counter = (BigDecimal) row.get("counter");
                var recomputed = (BigDecimal) row.get("recomputed");
                samples.incrementAndGet();
                if (counter.compareTo(cap) > 0) violations.add("counter " + counter + " > capacity " + cap);
                if (recomputed.compareTo(cap) > 0) violations.add("recomputed " + recomputed + " > capacity " + cap);
                if (counter.compareTo(recomputed) != 0) violations.add("counter " + counter + " != recomputed " + recomputed);
            }
            return null;
        });

        var futures = new java.util.ArrayList<Future<?>>();
        for (int i = 0; i < creators; i++) {
            futures.add(executor.submit(() -> {
                go.await();
                try {
                    var r = service.createReservation(new ReservationCreateRequest(UUID.randomUUID(), UUID.randomUUID(), feederId,
                            new BigDecimal("5.000"), new BigDecimal("2.000"), 30, 30));
                    service.confirmReservation(r.reservation().reservationId());
                } catch (GridCapacityException ignored) { /* insufficient capacity / revoked by curtailment: both are legitimate outcomes */ }
                return null;
            }));
        }
        futures.add(executor.submit(() -> {
            go.await();
            Thread.sleep(30);
            service.setFeederCapacity(feederId, new com.gridpulse.grid.dto.CapacityChangeRequest(new BigDecimal("40.000"), "TRANSFORMER_DERATE", null));
            return null;
        }));
        go.countDown();
        for (var f : futures) f.get(60, TimeUnit.SECONDS);
        stop.set(true);
        sampler.get(10, TimeUnit.SECONDS);
        executor.shutdown();

        assertThat(violations).as("INV-1 violated at some observation (%d samples)", samples.get()).isEmpty();
        assertThat(samples.get()).isGreaterThan(5);
        var audit = service.auditFeeder(feederId);
        assertThat(audit.consistent()).isTrue();
        assertThat(audit.recomputedCommittedKw()).isLessThanOrEqualTo(new BigDecimal("40.000"));
    }

    // ----------------------------------------------------------------
    // TC-G-10: releasing the SAME reservation concurrently must subtract its power exactly once (found by code review of the lock order)
    // ----------------------------------------------------------------
    @Test
    void tc_g10_concurrent_release_of_one_reservation_subtracts_exactly_once() throws Exception {
        var ids = new java.util.ArrayList<UUID>();
        for (int i = 0; i < 5; i++) {
            ids.add(service.createReservation(new ReservationCreateRequest(UUID.randomUUID(), UUID.randomUUID(), feederId,
                    new BigDecimal("5.000"), new BigDecimal("5.000"), 50, 30)).reservation().reservationId());
        }
        int threads = 20;
        var executor = Executors.newFixedThreadPool(threads);
        var go = new CountDownLatch(1);
        var released = new AtomicInteger();
        var futures = new java.util.ArrayList<Future<?>>();
        for (int i = 0; i < threads; i++) {
            futures.add(executor.submit(() -> {
                go.await();
                if (service.releaseReservation(ids.getFirst(), "SESSION_ENDED")) released.incrementAndGet();
                return null;
            }));
        }
        go.countDown();
        for (var f : futures) f.get(60, TimeUnit.SECONDS);
        executor.shutdown();

        assertThat(released.get()).as("exactly one caller performs the release").isEqualTo(1);
        var audit = service.auditFeeder(feederId);
        assertThat(audit.consistent()).as("stored counter %s vs recomputed %s", audit.storedCommittedKw(), audit.recomputedCommittedKw()).isTrue();
        assertThat(audit.recomputedCommittedKw()).isEqualByComparingTo("20.000");
        assertThat(audit.storedCommittedKw()).isEqualByComparingTo("20.000");
    }

    // ----------------------------------------------------------------
    // TC-G-11: confirm racing release / expiry on the same reservations must never leave a CONFIRMED row whose power was already subtracted
    // ----------------------------------------------------------------
    @Test
    void tc_g11_concurrent_confirm_and_release_keep_the_books_consistent() throws Exception {
        int n = 15;
        var ids = new java.util.ArrayList<UUID>();
        for (int i = 0; i < n; i++) {
            ids.add(service.createReservation(new ReservationCreateRequest(UUID.randomUUID(), UUID.randomUUID(), feederId,
                    new BigDecimal("3.000"), new BigDecimal("3.000"), 50, 30)).reservation().reservationId());
        }
        var executor = Executors.newFixedThreadPool(2 * n);
        var go = new CountDownLatch(1);
        var futures = new java.util.ArrayList<Future<?>>();
        for (var id : ids) {
            futures.add(executor.submit(() -> { go.await(); try { service.confirmReservation(id); } catch (GridCapacityException ignored) { } return null; }));
            futures.add(executor.submit(() -> { go.await(); service.releaseReservation(id, "SESSION_ENDED"); return null; }));
        }
        go.countDown();
        for (var f : futures) f.get(60, TimeUnit.SECONDS);
        executor.shutdown();

        var audit = service.auditFeeder(feederId);
        assertThat(audit.consistent()).as("stored %s vs recomputed %s", audit.storedCommittedKw(), audit.recomputedCommittedKw()).isTrue();
        assertThat(audit.recomputedCommittedKw()).isEqualByComparingTo("0");
        assertThat(reservationRepo.findAll()).allSatisfy(r -> assertThat(r.getStatus().name()).isEqualTo("RELEASED"));
    }

    // ---- Idempotency-Key on POST /feeders (contract common.yaml) ----
    @Test
    void tc_g12_feeder_creation_is_idempotent_on_the_key() {
        var key = UUID.randomUUID();
        var body = new com.gridpulse.grid.dto.FeederCreateRequest("Idem Feeder " + key, new BigDecimal("50"));
        var first = service.createFeeder(body, key);
        var replay = service.createFeeder(body, key);
        assertThat(replay.feederId()).isEqualTo(first.feederId());
        assertThat(jdbc.queryForObject("select count(*) from feeders where name = ?", Integer.class, body.name())).isEqualTo(1);

        var other = new com.gridpulse.grid.dto.FeederCreateRequest("Other " + key, new BigDecimal("60"));
        assertThatThrownBy(() -> service.createFeeder(other, key))
                .isInstanceOf(GridCapacityException.class).extracting("code").isEqualTo("IDEMPOTENCY_KEY_REUSED");
    }
}
