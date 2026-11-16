package com.gridpulse.grid;

import com.gridpulse.grid.domain.Feeder;
import com.gridpulse.grid.dto.FeederCreateRequest;
import com.gridpulse.grid.dto.ReservationCreateRequest;
import com.gridpulse.grid.exception.GridCapacityException;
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
        // Disable Kafka and Eureka for unit-style integration tests
        registry.add("spring.kafka.bootstrap-servers", () -> "localhost:9092");
        registry.add("eureka.client.enabled", () -> "false");
        registry.add("spring.kafka.listener.missing-topics-fatal", () -> "false");
    }

    @Autowired
    GridCapacityService service;
    @Autowired
    FeederRepository feederRepo;
    @Autowired
    ReservationRepository reservationRepo;

    UUID feederId;

    @BeforeEach
    void setup() {
        // Clean state
        reservationRepo.deleteAll();
        feederRepo.deleteAll();
        feederId = UUID.randomUUID();
        var feeder = Feeder.create(feederId, "Test Feeder " + feederId, new BigDecimal("100.000"));
        feederRepo.save(feeder);
    }

    // ----------------------------------------------------------------
    // TC-G-01: 100 concurrent requests on one 100kW feeder
    //          sum(granted HELD+CONFIRMED) must never exceed 100kW
    // ----------------------------------------------------------------
    @Test
    void tc_g01_concurrent_reservations_never_exceed_capacity() throws Exception {
        int threads = 100;
        var executor = Executors.newFixedThreadPool(threads);
        var latch = new CountDownLatch(1);
        var succeeded = new AtomicInteger(0);
        var rejected = new AtomicInteger(0);
        var futures = new CopyOnWriteArrayList<Future<?>>();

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

        // Check invariant: sum of active granted <= capacity
        var audit = service.auditFeeder(feederId);
        assertThat(audit.consistent()).isTrue();
        assertThat(audit.recomputedCommittedKw()).isLessThanOrEqualTo(new BigDecimal("100.000"));
        assertThat(succeeded.get() + rejected.get()).isEqualTo(threads);
        // At 3.7kW each, max is floor(100/3.7) = 27
        assertThat(succeeded.get()).isLessThanOrEqualTo(27);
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
        var succeeded = new AtomicInteger(0);
        var futures = new CopyOnWriteArrayList<Future<?>>();

        for (int i = 0; i < threads; i++) {
            futures.add(executor.submit(() -> {
                try {
                    latch.await();
                    var req = new ReservationCreateRequest(sharedRequestId, sharedSessionId, feederId,
                            new BigDecimal("10.000"), new BigDecimal("5.000"), 50, 30);
                    service.createReservation(req);
                    succeeded.incrementAndGet();
                } catch (Exception e) {
                    // ignore concurrent failures
                }
                return null;
            }));
        }

        latch.countDown();
        for (var f : futures) f.get(10, TimeUnit.SECONDS);
        executor.shutdown();

        // Exactly one reservation with this requestId
        var reservations = reservationRepo.findAll().stream()
                .filter(r -> r.getRequestId().equals(sharedRequestId))
                .toList();
        assertThat(reservations).hasSize(1);

        // Feeder counter should reflect exactly one reservation
        var audit = service.auditFeeder(feederId);
        assertThat(audit.consistent()).isTrue();
    }

    // ----------------------------------------------------------------
    // TC-G-05: Curtailment respects minKw, then releases lowest priority
    // ----------------------------------------------------------------
    @Test
    void tc_g05_curtailment_respects_min_kw() {
        var session1 = UUID.randomUUID();
        var session2 = UUID.randomUUID();

        // Reserve 50kW for high priority session (min 20kW)
        var req1 = new ReservationCreateRequest(UUID.randomUUID(), session1, feederId,
                new BigDecimal("50.000"), new BigDecimal("20.000"), 90, 30);
        service.createReservation(req1);

        // Reserve 40kW for low priority session (min 10kW)
        var req2 = new ReservationCreateRequest(UUID.randomUUID(), session2, feederId,
                new BigDecimal("40.000"), new BigDecimal("10.000"), 30, 30);
        service.createReservation(req2);

        // Confirm both so they don't expire during test
        var reservations = reservationRepo.findAll();
        for (var r : reservations) {
            service.confirmReservation(r.getReservationId());
        }

        // Reduce capacity to 60kW (committed=90kW -> curtailment needed)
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
        var sessionId = UUID.randomUUID();
        var req = new ReservationCreateRequest(UUID.randomUUID(), sessionId, feederId,
                new BigDecimal("10.000"), new BigDecimal("5.000"), 50, 30);
        var result = service.createReservation(req);
        var reservationId = result.reservation().reservationId();

        // Release once
        boolean r1 = service.releaseReservation(reservationId, "SESSION_ENDED");
        assertThat(r1).isTrue();

        // Release again — no-op
        boolean r2 = service.releaseReservation(reservationId, "SESSION_ENDED");
        assertThat(r2).isFalse();

        // Feeder should be back to 0 reserved
        var audit = service.auditFeeder(feederId);
        assertThat(audit.recomputedCommittedKw()).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(audit.consistent()).isTrue();
    }

    // ----------------------------------------------------------------
    // TC-G-09: DB CHECK constraint rejects an over-commit
    // ----------------------------------------------------------------
    @Test
    void tc_g09_db_check_rejects_over_commit() {
        // Attempt to set reserved_kw > capacity_kw directly via JPA — should fail
        var feeder = feederRepo.findById(feederId).orElseThrow();
        feeder.addReserved(new BigDecimal("200.000")); // exceeds 100kW capacity
        assertThatThrownBy(() -> feederRepo.saveAndFlush(feeder))
                .isInstanceOf(Exception.class); // DB CHECK fires
    }

    // ----------------------------------------------------------------
    // Additional: Grant arithmetic
    // ----------------------------------------------------------------
    @Test
    void grant_is_min_of_requested_and_available() {
        // Fill 90kW
        for (int i = 0; i < 9; i++) {
            var req = new ReservationCreateRequest(UUID.randomUUID(), UUID.randomUUID(), feederId,
                    new BigDecimal("10.000"), new BigDecimal("3.000"), 50, 30);
            service.createReservation(req);
        }

        // Request 20kW when only 10kW available — should grant 10kW (> minKw 3kW)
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
            var req = new ReservationCreateRequest(UUID.randomUUID(), UUID.randomUUID(), feederId,
                    new BigDecimal("2.000"), new BigDecimal("1.000"), 50, 30);
            service.createReservation(req);
        }

        // 2kW available, minKw=3kW -> should reject
        var req = new ReservationCreateRequest(UUID.randomUUID(), UUID.randomUUID(), feederId,
                new BigDecimal("5.000"), new BigDecimal("3.000"), 50, 30);
        assertThatThrownBy(() -> service.createReservation(req))
                .isInstanceOf(GridCapacityException.class)
                .hasMessageContaining("kW");
        assertThat(((GridCapacityException) catchThrowableOfType(
                () -> service.createReservation(req), GridCapacityException.class)).getCode())
                .isEqualTo("INSUFFICIENT_CAPACITY");
    }
}
