package com.gridpulse.grid.service;

import com.gridpulse.grid.domain.*;
import com.gridpulse.grid.dto.*;
import com.gridpulse.grid.event.GridEventPublisher;
import com.gridpulse.grid.exception.GridCapacityException;
import com.gridpulse.grid.repository.*;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.*;

/**
 * Core Grid Capacity Service — the authority for feeder capacity and reservations.
 * All mutating operations use a pessimistic row lock (SELECT FOR UPDATE) on the feeder row.
 * This guarantees INV-1 (reserved_kw <= capacity_kw) at every committed DB state.
 * See: docs/architecture/05-consistency-and-transactions.md §2
 */
@Service
public class GridCapacityService {

    private static final Logger log = LoggerFactory.getLogger(GridCapacityService.class);

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private io.micrometer.core.instrument.MeterRegistry dupMeters;
    private static final String CONSUMER_NAME = "grid-capacity-service";

    private final FeederRepository feederRepo;
    private final ReservationRepository reservationRepo;
    private final CapacityChangeRepository capacityChangeRepo;
    private final ProcessedEventRepository processedEventRepo;
    private final GridEventPublisher eventPublisher;
    private final MeterRegistry meterRegistry;

    // Metrics
    private final Counter reservationCreatedCounter;
    private final Counter reservationInsufficientCounter;
    private final Counter reservationDuplicateCounter;
    private final Counter reservationConfirmedCounter;
    private final Counter reservationExpiredCounter;
    private final Counter reservationReleasedCounter;
    private final Counter capacityViolationsCounter;
    private final Timer reservationLockWaitTimer;

    @jakarta.persistence.PersistenceContext
    private jakarta.persistence.EntityManager em;

    @org.springframework.beans.factory.annotation.Autowired
    private IdempotencyKeys idempotencyKeys;

    public GridCapacityService(FeederRepository feederRepo,
                                ReservationRepository reservationRepo,
                                CapacityChangeRepository capacityChangeRepo,
                                ProcessedEventRepository processedEventRepo,
                                GridEventPublisher eventPublisher,
                                MeterRegistry meterRegistry) {
        this.feederRepo = feederRepo;
        this.reservationRepo = reservationRepo;
        this.capacityChangeRepo = capacityChangeRepo;
        this.processedEventRepo = processedEventRepo;
        this.eventPublisher = eventPublisher;
        this.meterRegistry = meterRegistry;

        this.reservationCreatedCounter = Counter.builder("gridpulse_reservation_operations_total")
                .tag("op", "create").tag("result", "ok").register(meterRegistry);
        this.reservationInsufficientCounter = Counter.builder("gridpulse_reservation_operations_total")
                .tag("op", "create").tag("result", "insufficient").register(meterRegistry);
        this.reservationDuplicateCounter = Counter.builder("gridpulse_reservation_operations_total")
                .tag("op", "create").tag("result", "duplicate").register(meterRegistry);
        this.reservationConfirmedCounter = Counter.builder("gridpulse_reservation_operations_total")
                .tag("op", "confirm").tag("result", "ok").register(meterRegistry);
        this.reservationExpiredCounter = Counter.builder("gridpulse_reservation_operations_total")
                .tag("op", "confirm").tag("result", "expired").register(meterRegistry);
        this.reservationReleasedCounter = Counter.builder("gridpulse_reservation_operations_total")
                .tag("op", "release").tag("result", "ok").register(meterRegistry);
        this.capacityViolationsCounter = Counter.builder("gridpulse_capacity_violations_total")
                .register(meterRegistry);
        this.reservationLockWaitTimer = Timer.builder("gridpulse_reservation_lock_wait_seconds")
                .description("Time waiting for feeder row lock")
                .register(meterRegistry);
    }

    // ========================================================
    // Feeder management
    // ========================================================

    @Transactional
    public FeederDto createFeeder(FeederCreateRequest req, UUID idempotencyKey) {
        var canonical = req.toString();
        var replay = idempotencyKeys.begin(idempotencyKey, "POST /feeders", canonical);
        if (replay.isPresent()) {
            return getFeeder(replay.get());
        }
        var feeder = Feeder.create(UUID.randomUUID(), req.name(), req.capacityKw());
        feeder = feederRepo.save(feeder);
        idempotencyKeys.complete(idempotencyKey, "POST /feeders", canonical, 201, feeder.getFeederId());
        log.info("Created feeder name={} id={} capacity={}kW", feeder.getName(), feeder.getFeederId(), feeder.getCapacityKw());
        registerFeederMetrics(feeder.getFeederId(), feeder.getName());
        return toDto(feeder);
    }

    @Transactional(readOnly = true)
    public FeederDto getFeeder(UUID feederId) {
        return feederRepo.findById(feederId)
                .map(this::toDto)
                .orElseThrow(() -> GridCapacityException.notFound("Feeder not found: " + feederId));
    }

    @Transactional(readOnly = true)
    public org.springframework.data.domain.Page<FeederDto> listFeeders(int page, int size) {
        return feederRepo.findAll(PageRequest.of(page, size)).map(this::toDto);
    }

    @Transactional
    public CapacityChangeResultDto setFeederCapacity(UUID feederId, CapacityChangeRequest req) {
        var lockStart = System.nanoTime();
        var feeder = feederRepo.findByIdForUpdate(feederId)
                .orElseThrow(() -> GridCapacityException.notFound("Feeder not found: " + feederId));
        reservationLockWaitTimer.record(System.nanoTime() - lockStart, java.util.concurrent.TimeUnit.NANOSECONDS);

        // Optimistic version check if supplied
        if (req.expectedVersion() != null && feeder.getVersion() != req.expectedVersion()) {
            throw GridCapacityException.conflict(
                    "Version mismatch: expected " + req.expectedVersion() + " but current is " + feeder.getVersion());
        }

        var previousKw = feeder.getCapacityKw();
        var newCapacity = req.capacityKw();
        var adjustedCount = 0;
        var releasedCount = 0;
        var curtailed = false;

        // Curtailment if reduction below committed (§2.4)
        if (newCapacity.compareTo(feeder.getReservedKw()) < 0) {
            curtailed = true;
            var target = newCapacity;
            var activeReservations = reservationRepo.findActiveByFeederIdOrderedForCurtailment(feederId);

            // Pass 1: reduce toward minKw (never below)
            for (var r : activeReservations) {
                if (feeder.getReservedKw().compareTo(target) <= 0) break;
                var excess = feeder.getReservedKw().subtract(target);
                var canReduce = r.getGrantedKw().subtract(r.getMinKw());
                if (canReduce.compareTo(BigDecimal.ZERO) > 0) {
                    var reduce = excess.min(canReduce).setScale(3, RoundingMode.CEILING);
                    var prevGrant = r.getGrantedKw();
                    r.adjustGrantedKw(r.getGrantedKw().subtract(reduce));
                    feeder.subtractReserved(reduce);
                    reservationRepo.save(r);
                    var correlationId = UUID.randomUUID();
                    eventPublisher.publishReservationAdjusted(r, prevGrant, correlationId);
                    adjustedCount++;
                }
            }

            // Pass 2: release lowest priority/newest if still over
            for (var r : activeReservations) {
                if (feeder.getReservedKw().compareTo(target) <= 0) break;
                if (!r.isActive()) continue; // may have been adjusted to minKw in pass 1
                feeder.subtractReserved(r.getGrantedKw());
                r.release(Reservation.ReleaseReason.REVOKED_CAPACITY, Instant.now());
                reservationRepo.save(r);
                var correlationId = UUID.randomUUID();
                eventPublisher.publishReservationReleased(r, correlationId);
                releasedCount++;
            }
        }

        feeder.setCapacityKw(newCapacity);
        feederRepo.save(feeder);

        var change = CapacityChange.create(feederId, previousKw, newCapacity,
                req.reason(), feeder.getReservedKw(), curtailed);
        capacityChangeRepo.save(change);

        var correlationId = UUID.randomUUID();
        eventPublisher.publishCapacityChanged(feederId, feeder.getVersion(), previousKw, newCapacity,
                feeder.getReservedKw(), feeder.availableKw(), req.reason(), curtailed, correlationId);

        log.info("Feeder {} capacity changed from {}kW to {}kW; curtailed={} adjusted={} released={}",
                feederId, previousKw, newCapacity, curtailed, adjustedCount, releasedCount);

        return new CapacityChangeResultDto(toDto(feeder), curtailed, adjustedCount, releasedCount);
    }

    @Transactional(readOnly = true)
    public FeederAuditDto auditFeeder(UUID feederId) {
        var feeder = feederRepo.findById(feederId)
                .orElseThrow(() -> GridCapacityException.notFound("Feeder not found: " + feederId));
        var recomputed = reservationRepo.sumActiveGrantedKw(feederId);
        var stored = feeder.getReservedKw();
        var consistent = stored.compareTo(recomputed) == 0 && recomputed.compareTo(feeder.getCapacityKw()) <= 0;

        if (!consistent) {
            capacityViolationsCounter.increment();
            log.error("AUDIT INCONSISTENCY for feeder {}: stored={}kW recomputed={}kW capacity={}kW",
                    feederId, stored, recomputed, feeder.getCapacityKw());
        }

        return new FeederAuditDto(feederId, feeder.getCapacityKw(), stored, recomputed, consistent);
    }

    // ========================================================
    // Reservation protocol
    // ========================================================

    /**
     * Create reservation — the critical path.
     * Uses SELECT FOR UPDATE on feeder to serialize all writers of this feeder.
     * Idempotent on requestId.
     * Returns the existing reservation (200) if requestId is a replay.
     * Returns the new reservation (201) if granted.
     * Throws INSUFFICIENT_CAPACITY (409) if granted < minKw.
     */
    @Transactional
    public ReservationResult createReservation(ReservationCreateRequest req) {
        // Idempotency: check for existing reservation with this requestId
        var existing = reservationRepo.findByRequestId(req.requestId());
        if (existing.isPresent()) {
            reservationDuplicateCounter.increment();
            log.debug("Reservation request {} already exists, returning existing", req.requestId());
            return new ReservationResult(toDto(existing.get()), false); // false = was replay (200)
        }

        // Acquire feeder lock — serializes all concurrent requests for this feeder
        var lockStart = System.nanoTime();
        var feeder = feederRepo.findByIdForUpdate(req.feederId())
                .orElseThrow(() -> GridCapacityException.notFound("Feeder not found: " + req.feederId()));
        reservationLockWaitTimer.record(System.nanoTime() - lockStart, java.util.concurrent.TimeUnit.NANOSECONDS);

        var available = feeder.availableKw();
        var granted = req.requestedKw().min(available).setScale(3, RoundingMode.FLOOR);

        if (granted.compareTo(req.minKw()) < 0) {
            reservationInsufficientCounter.increment();
            log.debug("Insufficient capacity for feeder {}: available={}kW requested={}kW min={}kW",
                    req.feederId(), available, req.requestedKw(), req.minKw());
            throw GridCapacityException.insufficientCapacity(
                    String.format("Available %s kW < minKw %s kW on feeder %s",
                            available, req.minKw(), req.feederId()));
        }

        var now = Instant.now();
        var expiresAt = now.plusSeconds(req.effectiveTtlSec());
        var reservation = Reservation.create(
                UUID.randomUUID(), req.requestId(), req.sessionId(),
                req.feederId(), granted, req.minKw(), req.priority(), expiresAt);

        feeder.addReserved(granted);
        reservationRepo.save(reservation);
        feederRepo.save(feeder);

        reservationCreatedCounter.increment();
        log.info("Reservation created: id={} session={} feeder={} granted={}kW expires={}",
                reservation.getReservationId(), req.sessionId(), req.feederId(), granted, expiresAt);

        return new ReservationResult(toDto(reservation), true); // true = was created (201)
    }

    /**
     * Confirm reservation — called by Charging Session Service (S4).
     * HELD + not expired -> CONFIRMED.
     * Already CONFIRMED -> 200 (idempotent).
     * HELD but expired -> releases it, returns 409 RESERVATION_EXPIRED.
     * RELEASED -> 409 RESERVATION_RELEASED.
     */
    // Protocol: lock the feeder FIRST, then read the reservation (a state read before the lock can be stale).
    // noRollbackFor: the expiry branch writes (releases + returns the power) and then reports 409; without it that release rolled back.
    @Transactional(noRollbackFor = GridCapacityException.class)
    public ReservationDto confirmReservation(UUID reservationId) {
        var feederId = reservationRepo.findFeederIdById(reservationId)
                .orElseThrow(() -> GridCapacityException.notFound("Reservation not found: " + reservationId));
        var lockStart = System.nanoTime();
        var lockedFeeder = feederRepo.findByIdForUpdate(feederId)
                .orElseThrow(() -> GridCapacityException.notFound("Feeder not found"));
        reservationLockWaitTimer.record(System.nanoTime() - lockStart, java.util.concurrent.TimeUnit.NANOSECONDS);
        var reservation = reservationRepo.findById(reservationId)
                .orElseThrow(() -> GridCapacityException.notFound("Reservation not found: " + reservationId));
        em.refresh(reservation);

        var now = Instant.now();

        return switch (reservation.getStatus()) {
            case CONFIRMED -> {
                // Idempotent
                reservationConfirmedCounter.increment();
                yield toDto(reservation);
            }
            case HELD -> {
                if (reservation.isExpired(now)) {
                    // Expired: release it, return 409
                    lockedFeeder.subtractReserved(reservation.getGrantedKw());
                    reservation.release(Reservation.ReleaseReason.EXPIRED, now);
                    reservationRepo.save(reservation);
                    feederRepo.save(lockedFeeder);
                    reservationExpiredCounter.increment();
                    eventPublisher.publishReservationReleased(reservation, UUID.randomUUID());
                    log.info("Reservation {} expired during confirm attempt", reservationId);
                    throw GridCapacityException.reservationExpired("Reservation " + reservationId + " has expired");
                }
                // Acquire feeder lock to protect the counter (not strictly needed for confirm, but consistent)
                reservation.confirm(now);
                reservationRepo.save(reservation);
                reservationConfirmedCounter.increment();
                log.info("Reservation {} confirmed", reservationId);
                yield toDto(reservation);
            }
            case RELEASED -> {
                reservationExpiredCounter.increment();
                throw GridCapacityException.reservationReleased("Reservation " + reservationId + " is already released");
            }
        };
    }

    /**
     * Release reservation — idempotent.
     * Returns false if already released (no-op), true if newly released.
     */
    @Transactional
    public boolean releaseReservation(UUID reservationId, String reason) {
        var feederId = reservationRepo.findFeederIdById(reservationId)
                .orElseThrow(() -> GridCapacityException.notFound("Reservation not found: " + reservationId));
        var lockStart = System.nanoTime();
        var feeder = feederRepo.findByIdForUpdate(feederId)
                .orElseThrow(() -> GridCapacityException.notFound("Feeder not found"));
        reservationLockWaitTimer.record(System.nanoTime() - lockStart, java.util.concurrent.TimeUnit.NANOSECONDS);
        // Read the state only now that the feeder lock is held: concurrent releasers used to all see "not released" and each subtract again.
        var reservation = reservationRepo.findById(reservationId)
                .orElseThrow(() -> GridCapacityException.notFound("Reservation not found: " + reservationId));
        em.refresh(reservation);

        if (reservation.getStatus() == Reservation.Status.RELEASED) {
            log.debug("Reservation {} already released, no-op", reservationId);
            return false;
        }

        var releaseReason = Reservation.ReleaseReason.valueOf(reason);
        feeder.subtractReserved(reservation.getGrantedKw());
        reservation.release(releaseReason, Instant.now());
        reservationRepo.save(reservation);
        feederRepo.save(feeder);
        reservationReleasedCounter.increment();

        eventPublisher.publishReservationReleased(reservation, UUID.randomUUID());
        log.info("Reservation {} released with reason {}", reservationId, reason);
        return true;
    }

    @Transactional(readOnly = true)
    public ReservationDto getReservation(UUID reservationId) {
        return reservationRepo.findById(reservationId)
                .map(this::toDto)
                .orElseThrow(() -> GridCapacityException.notFound("Reservation not found: " + reservationId));
    }

    @Transactional(readOnly = true)
    public org.springframework.data.domain.Page<ReservationDto> listReservations(
            UUID feederId, UUID sessionId, String status, int page, int size) {
        var pageable = PageRequest.of(page, size);
        if (feederId != null && status != null) {
            return reservationRepo.findByFeederIdAndStatus(feederId, Reservation.Status.valueOf(status), pageable)
                    .map(this::toDto);
        }
        if (sessionId != null && status != null) {
            return reservationRepo.findBySessionIdAndStatus(sessionId, Reservation.Status.valueOf(status), pageable)
                    .map(this::toDto);
        }
        if (feederId != null) {
            return reservationRepo.findByFeederId(feederId, pageable).map(this::toDto);
        }
        if (sessionId != null) {
            return reservationRepo.findBySessionId(sessionId, pageable).map(this::toDto);
        }
        if (status != null) {
            return reservationRepo.findByStatus(Reservation.Status.valueOf(status), pageable).map(this::toDto);
        }
        return reservationRepo.findAll(pageable).map(this::toDto);
    }

    // ========================================================
    // Idempotent consumer for session terminal events
    // ========================================================

    @Transactional
    public void handleSessionTerminalEvent(UUID eventId, UUID sessionId, String reason) {
        // Idempotency check
        if (processedEventRepo.existsByIdConsumerAndIdEventId(CONSUMER_NAME, eventId)) {
            if (dupMeters != null) dupMeters.counter("gridpulse_events_duplicate_total", "consumer", CONSUMER_NAME).increment();
            log.debug("Event {} already processed, skipping", eventId);
            return;
        }

        // Find active reservation for this session and release it
        reservationRepo.findActiveBySessionId(sessionId).ifPresent(reservation -> {
            var lockStart = System.nanoTime();
            var feeder = feederRepo.findByIdForUpdate(reservation.getFeederId()).orElse(null);
            reservationLockWaitTimer.record(System.nanoTime() - lockStart, java.util.concurrent.TimeUnit.NANOSECONDS);

            em.refresh(reservation);   // read before the lock may be stale (concurrent release / expiry)

            if (feeder != null && reservation.isActive()) {
                feeder.subtractReserved(reservation.getGrantedKw());
                reservation.release(Reservation.ReleaseReason.SESSION_ENDED, Instant.now());
                reservationRepo.save(reservation);
                feederRepo.save(feeder);
                eventPublisher.publishReservationReleased(reservation, UUID.randomUUID());
                log.info("Released reservation {} for session {} (reason: {})",
                        reservation.getReservationId(), sessionId, reason);
            }
        });

        // Mark as processed in same transaction
        processedEventRepo.save(new ProcessedEvent(CONSUMER_NAME, eventId));
    }

    // ========================================================
    // Helpers
    // ========================================================

    private FeederDto toDto(Feeder feeder) {
        return new FeederDto(
                feeder.getFeederId(),
                feeder.getName(),
                feeder.getCapacityKw(),
                feeder.getReservedKw(),
                feeder.availableKw(),
                feeder.getVersion(),
                feeder.getUpdatedAt()
        );
    }

    private ReservationDto toDto(Reservation r) {
        return new ReservationDto(
                r.getReservationId(),
                r.getRequestId(),
                r.getSessionId(),
                r.getFeederId(),
                r.getGrantedKw(),
                r.getMinKw(),
                r.getPriority(),
                r.getStatus().name(),
                r.getReleaseReason(),
                r.hasExpiry() ? r.getExpiresAt() : null,
                r.getConfirmedAt(),
                r.getCreatedAt()
        );
    }

    private void registerFeederMetrics(UUID feederId, String feederName) {
        Gauge.builder("gridpulse_feeder_capacity_kw", feederRepo, repo ->
                        repo.findById(feederId).map(f -> f.getCapacityKw().doubleValue()).orElse(0.0))
                .tag("feeder", feederName)
                .register(meterRegistry);
        Gauge.builder("gridpulse_feeder_reserved_kw", feederRepo, repo ->
                        repo.findById(feederId).map(f -> f.getReservedKw().doubleValue()).orElse(0.0))
                .tag("feeder", feederName)
                .register(meterRegistry);
        Gauge.builder("gridpulse_feeder_available_kw", feederRepo, repo ->
                        repo.findById(feederId).map(f -> f.availableKw().doubleValue()).orElse(0.0))
                .tag("feeder", feederName)
                .register(meterRegistry);
    }

    /** Result carrier: reservation + whether it was newly created (201) vs replayed (200). */
    public record ReservationResult(ReservationDto reservation, boolean created) {}
}
