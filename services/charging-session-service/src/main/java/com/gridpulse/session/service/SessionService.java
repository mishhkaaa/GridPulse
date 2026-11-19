package com.gridpulse.session.service;

import com.gridpulse.session.client.GridConfirmClient;
import com.gridpulse.session.domain.*;
import com.gridpulse.session.dto.SessionCreateRequest;
import com.gridpulse.session.event.SessionEventPublisher;
import com.gridpulse.session.exception.InvalidStateTransitionException;
import com.gridpulse.session.exception.SessionException;
import com.gridpulse.session.repository.*;
import io.micrometer.core.instrument.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Core Session Service — the authority for charging session lifecycle.
 * All state changes go through ChargingSession.transition() (INV-5).
 * Doc: docs/architecture/05-consistency-and-transactions.md §3
 */
@Service
public class SessionService {

    private static final Logger log = LoggerFactory.getLogger(SessionService.class);

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private io.micrometer.core.instrument.MeterRegistry dupMeters;
    private static final String CONSUMER = "charging-session-service";
    private static final List<SessionStatus> TERMINAL = SessionStatus.TERMINAL.stream().toList();

    private final ChargingSessionRepository sessionRepo;
    private final SessionTransitionRepository transitionRepo;
    private final ProcessedEventRepository processedEventRepo;
    private final SessionEventPublisher eventPublisher;
    private final GridConfirmClient gridClient;
    private final MeterRegistry meterRegistry;

    @org.springframework.beans.factory.annotation.Autowired
    private IdempotencyKeys idempotencyKeys;

    private final Counter requestsTotal;
    private final Counter transitionsTotal;
    private final Counter eventsIgnored;
    private final Timer timeToCharging;

    public SessionService(ChargingSessionRepository sessionRepo,
                           SessionTransitionRepository transitionRepo,
                           ProcessedEventRepository processedEventRepo,
                           SessionEventPublisher eventPublisher,
                           GridConfirmClient gridClient,
                           MeterRegistry meterRegistry) {
        this.sessionRepo = sessionRepo;
        this.transitionRepo = transitionRepo;
        this.processedEventRepo = processedEventRepo;
        this.eventPublisher = eventPublisher;
        this.gridClient = gridClient;
        this.meterRegistry = meterRegistry;

        this.requestsTotal = Counter.builder("gridpulse_charging_requests_total").register(meterRegistry);
        this.transitionsTotal = Counter.builder("gridpulse_session_transitions_total")
                .tag("from", "").tag("to", "").register(meterRegistry);
        this.eventsIgnored = Counter.builder("gridpulse_events_ignored_total")
                .tag("reason", "stale").tag("consumer", CONSUMER).register(meterRegistry);
        this.timeToCharging = Timer.builder("gridpulse_session_time_to_charging_seconds")
                .description("Time from session creation to CHARGING state")
                .register(meterRegistry);

        // Active session gauge by status
        for (var status : SessionStatus.values()) {
            Gauge.builder("gridpulse_sessions_active", sessionRepo,
                    repo -> repo.findByStatus(status, PageRequest.of(0, 1)).getTotalElements())
                    .tag("status", status.name()).register(meterRegistry);
        }
    }

    // ================================================================
    // Session creation (INV-7: session + outbox in one TX)
    // ================================================================

    @Transactional
    public ChargingSession createSession(SessionCreateRequest req, UUID idempotencyKey) {
        // Idempotency-Key first: a replay must return the original session even if the request would no longer validate (e.g. departureAt now past).
        var canonical = req.toString();
        var replay = idempotencyKeys.begin(idempotencyKey, "POST /sessions", canonical);
        if (replay.isPresent()) {
            return getSession(replay.get());
        }

        // Validate
        if (req.targetSocPercent().compareTo(req.initialSocPercent()) <= 0) {
            throw SessionException.validationFailed("targetSocPercent must be greater than initialSocPercent");
        }
        if (!req.departureAt().isAfter(Instant.now())) {
            throw SessionException.validationFailed("departureAt must be in the future");
        }

        // INV-6: one open session per vehicle
        var existing = sessionRepo.findByVehicleIdAndStatusNotIn(req.vehicleId(), TERMINAL);
        if (existing.isPresent()) {
            throw SessionException.conflict("Vehicle " + req.vehicleId() + " already has an open session");
        }

        var session = ChargingSession.create(UUID.randomUUID(), req.vehicleId(),
                req.stationId(), req.initialSocPercent(), req.targetSocPercent(), req.departureAt());
        try {
            // saveAndFlush: the one_open_session_per_vehicle unique index (INV-6) fires at flush. Two concurrent requests both pass the
            // check above; the loser must become the documented 409, not an escaped constraint error / HTTP 500.
            sessionRepo.saveAndFlush(session);
        } catch (org.springframework.dao.DataIntegrityViolationException e) {
            throw SessionException.conflict("Vehicle " + req.vehicleId() + " already has an open session");
        }

        var t = new SessionTransition(session.getSessionId(), null, SessionStatus.REQUESTED,
                "POST /sessions", null, null, Instant.now());
        transitionRepo.save(t);

        idempotencyKeys.complete(idempotencyKey, "POST /sessions", canonical, 202, session.getSessionId());

        // Outbox: charging.requested (INV-7: same TX)
        var correlationId = UUID.randomUUID();
        eventPublisher.publishChargingRequested(session, correlationId);

        requestsTotal.increment();
        log.info("Session created: id={} vehicle={}", session.getSessionId(), req.vehicleId());
        return session;
    }

    @Transactional(readOnly = true)
    public ChargingSession getSession(UUID sessionId) {
        return sessionRepo.findById(sessionId)
                .orElseThrow(() -> SessionException.notFound("Session not found: " + sessionId));
    }

    @Transactional(readOnly = true)
    public Page<ChargingSession> listSessions(String status, UUID vehicleId, UUID stationId,
                                               Boolean activeOnly, int page, int size) {
        var pageable = PageRequest.of(page, size);
        if (activeOnly != null && activeOnly) return sessionRepo.findActive(TERMINAL, pageable);
        if (status != null) return sessionRepo.findByStatus(SessionStatus.valueOf(status), pageable);
        if (vehicleId != null) return sessionRepo.findByVehicleId(vehicleId, pageable);
        if (stationId != null) return sessionRepo.findByStationId(stationId, pageable);
        return sessionRepo.findAll(pageable);
    }

    @Transactional(readOnly = true)
    public List<SessionTransition> getTransitions(UUID sessionId) {
        if (!sessionRepo.existsById(sessionId)) throw SessionException.notFound("Session not found: " + sessionId);
        return transitionRepo.findBySessionIdOrderByAt(sessionId);
    }

    // ================================================================
    // API-triggered transitions
    // ================================================================

    @Transactional
    public ChargingSession cancelSession(UUID sessionId, String reason) {
        var session = sessionRepo.findByIdForUpdate(sessionId)
                .orElseThrow(() -> SessionException.notFound("Session not found: " + sessionId));

        if (session.getStatus() == SessionStatus.CANCELLED) return session; // idempotent

        if (session.getStatus().isTerminal()) {
            throw new InvalidStateTransitionException(session.getStatus(),
                    SessionStatus.CANCELLED, SessionStatus.TransitionTrigger.API_CANCEL);
        }

        var previousStatus = session.getStatus().name();
        applyTransition(session, SessionStatus.CANCELLED, SessionStatus.TransitionTrigger.API_CANCEL, reason, null);
        var correlationId = UUID.randomUUID();
        eventPublisher.publishChargingCancelled(session, reason, previousStatus, correlationId, null);
        return sessionRepo.save(session);
    }

    @Transactional
    public ChargingSession pauseSession(UUID sessionId) {
        var session = sessionRepo.findByIdForUpdate(sessionId)
                .orElseThrow(() -> SessionException.notFound("Session not found: " + sessionId));

        if (session.getStatus() == SessionStatus.PAUSED) return session; // idempotent

        applyTransition(session, SessionStatus.PAUSED, SessionStatus.TransitionTrigger.API_PAUSE,
                "VEHICLE_REQUEST", null);
        eventPublisher.publishChargingPaused(session, "VEHICLE_REQUEST", UUID.randomUUID(), null);
        return sessionRepo.save(session);
    }

    @Transactional
    public ChargingSession resumeSession(UUID sessionId) {
        var session = sessionRepo.findByIdForUpdate(sessionId)
                .orElseThrow(() -> SessionException.notFound("Session not found: " + sessionId));

        if (session.getStatus() != SessionStatus.PAUSED) {
            throw new InvalidStateTransitionException(session.getStatus(),
                    SessionStatus.CHARGING, SessionStatus.TransitionTrigger.API_RESUME);
        }

        // Check reservation is still CONFIRMED (we don't call Grid here; that's done at confirm step)
        if (session.getReservationId() == null) {
            // No reservation → go WAITING
            applyTransition(session, SessionStatus.WAITING,
                    SessionStatus.TransitionTrigger.RESERVATION_RELEASED_REVOKED,
                    "RESUME_NO_RESERVATION", null);
            var corrId = UUID.randomUUID();
            eventPublisher.publishChargingRequested(session, corrId);
            return sessionRepo.save(session);
        }

        applyTransition(session, SessionStatus.CHARGING, SessionStatus.TransitionTrigger.API_RESUME, null, null);
        eventPublisher.publishChargingResumed(session, UUID.randomUUID(), null);
        return sessionRepo.save(session);
    }

    // ================================================================
    // Kafka event handlers
    // ================================================================

    @Transactional
    public void handleAllocationCreated(UUID eventId, UUID sessionId, int attempt,
                                         UUID chargerId, UUID feederId, UUID reservationId,
                                         BigDecimal grantedKw, BigDecimal energyKwh,
                                         Instant reservationExpiresAt,
                                         UUID correlationId, UUID causationId) {
        handleAllocationCreated(eventId, sessionId, attempt, null, chargerId, feederId, reservationId, grantedKw, energyKwh,
                reservationExpiresAt, correlationId, causationId);
    }

    @Transactional
    public void handleAllocationCreated(UUID eventId, UUID sessionId, int attempt, UUID stationId,
                                         UUID chargerId, UUID feederId, UUID reservationId,
                                         BigDecimal grantedKw, BigDecimal energyKwh,
                                         Instant reservationExpiresAt,
                                         UUID correlationId, UUID causationId) {
        if (!dedup(eventId)) return;

        var session = sessionRepo.findByIdForUpdate(sessionId).orElse(null);
        if (session == null) {
            log.warn("allocation.created for unknown session {}", sessionId);
            return;
        }

        // Guard: stale event (attempt mismatch)
        if (session.getAttempt() != attempt) {
            eventsIgnored.increment();
            log.debug("Stale allocation.created for session {} attempt {} (current {})",
                    sessionId, attempt, session.getAttempt());
            return;
        }

        if (session.getStatus() != SessionStatus.REQUESTED && session.getStatus() != SessionStatus.WAITING) {
            eventsIgnored.increment();
            return;
        }

        session.applyAllocation(stationId, chargerId, feederId, reservationId, grantedKw, energyKwh);
        applyTransition(session, SessionStatus.RESERVED,
                SessionStatus.TransitionTrigger.ALLOCATION_CREATED, null, causationId);
        sessionRepo.save(session);

        // Confirm step (S4) — async from this transaction commit
        confirmReservationStep(session, correlationId, causationId);
    }

    @Transactional
    public void handleAllocationRejected(UUID eventId, UUID sessionId, int attempt,
                                          String reason, boolean retryable,
                                          UUID correlationId, UUID causationId) {
        if (!dedup(eventId)) return;

        var session = sessionRepo.findByIdForUpdate(sessionId).orElse(null);
        if (session == null) return;

        if (session.getAttempt() != attempt) {
            eventsIgnored.increment();
            return;
        }

        var trigger = retryable
                ? SessionStatus.TransitionTrigger.ALLOCATION_REJECTED_RETRYABLE
                : SessionStatus.TransitionTrigger.ALLOCATION_REJECTED_FINAL;
        var to = retryable ? SessionStatus.WAITING : SessionStatus.FAILED;

        var previousStatus = session.getStatus().name();
        applyTransition(session, to, trigger, reason, causationId);

        if (!retryable) {
            eventPublisher.publishChargingFailed(session, reason, previousStatus, correlationId, causationId);
        }
        sessionRepo.save(session);
    }

    @Transactional
    public void handleReservationReleased(UUID eventId, UUID reservationId,
                                           UUID sessionId, String reason,
                                           UUID correlationId, UUID causationId) {
        if (!dedup(eventId)) return;

        var session = sessionRepo.findByIdForUpdate(sessionId).orElse(null);
        if (session == null) return;

        // Guard: event is for a different reservation
        if (!reservationId.equals(session.getReservationId())) {
            eventsIgnored.increment();
            log.debug("Stale reservation.released for session {} (different reservationId)", sessionId);
            return;
        }

        var status = session.getStatus();
        if (status == SessionStatus.RESERVED) {
            applyTransition(session, SessionStatus.WAITING,
                    SessionStatus.TransitionTrigger.RESERVATION_RELEASED, reason, causationId);
            eventPublisher.publishChargingRequested(session, correlationId);
            sessionRepo.save(session);
        } else if (status == SessionStatus.CHARGING || status == SessionStatus.PAUSED) {
            if ("REVOKED_CAPACITY".equals(reason)) {
                applyTransition(session, SessionStatus.WAITING,
                        SessionStatus.TransitionTrigger.RESERVATION_RELEASED_REVOKED, reason, causationId);
                eventPublisher.publishChargingRequested(session, correlationId);
                sessionRepo.save(session);
            }
        }
    }

    @Transactional
    public void handleReservationAdjusted(UUID eventId, UUID reservationId,
                                           UUID sessionId, BigDecimal newGrantedKw,
                                           UUID correlationId) {
        if (!dedup(eventId)) return;

        var session = sessionRepo.findByIdForUpdate(sessionId).orElse(null);
        if (session == null) return;

        if (!reservationId.equals(session.getReservationId())) {
            eventsIgnored.increment();
            return;
        }

        // Only update kW; no state change
        session.updateAllocatedPower(newGrantedKw);
        sessionRepo.save(session);
        log.info("Session {} allocated power adjusted to {}kW", sessionId, newGrantedKw);
    }

    @Transactional
    public void handleStationOffline(UUID eventId, UUID stationId, UUID correlationId) {
        if (!dedup(eventId)) return;

        var sessions = sessionRepo.findChargingByStation(stationId);
        for (var session : sessions) {
            applyTransition(session, SessionStatus.PAUSED,
                    SessionStatus.TransitionTrigger.STATION_OFFLINE, "STATION_OFFLINE", null);
            eventPublisher.publishChargingPaused(session, "STATION_OFFLINE", correlationId, eventId);
            sessionRepo.save(session);
        }
        log.info("Paused {} sessions for offline station {}", sessions.size(), stationId);
    }

    @Transactional
    public void handleChargerFaulted(UUID eventId, UUID chargerId, UUID correlationId) {
        if (!dedup(eventId)) return;

        var sessions = sessionRepo.findActiveByCharger(chargerId);
        for (var session : sessions) {
            if (session.getStatus() == SessionStatus.CHARGING) {
                applyTransition(session, SessionStatus.PAUSED,
                        SessionStatus.TransitionTrigger.CHARGER_FAULTED, "CHARGER_FAULTED", null);
                eventPublisher.publishChargingPaused(session, "CHARGER_FAULTED", correlationId, eventId);
                sessionRepo.save(session);
            }
        }
    }

    @Transactional
    public void handleStationOnline(UUID eventId, UUID stationId, UUID correlationId) {
        if (!dedup(eventId)) return;
        // Sessions paused by station offline may resume — handled by SessionScheduler
        log.debug("Station {} online; scheduler will re-drive PAUSED sessions", stationId);
    }

    @Transactional
    public void handleChargerRecovered(UUID eventId, UUID chargerId, UUID correlationId) {
        if (!dedup(eventId)) return;

        var sessions = sessionRepo.findActiveByCharger(chargerId);
        for (var session : sessions) {
            if (session.getStatus() == SessionStatus.PAUSED && session.getReservationId() != null) {
                applyTransition(session, SessionStatus.CHARGING,
                        SessionStatus.TransitionTrigger.CHARGER_RECOVERED, null, eventId);
                eventPublisher.publishChargingResumed(session, correlationId, eventId);
                sessionRepo.save(session);
            }
        }
    }

    @Transactional
    public void handleMeterProgress(UUID eventId, UUID sessionId,
                                     BigDecimal deliveredKwh, BigDecimal socPercent,
                                     UUID correlationId, UUID causationId) {
        if (!dedup(eventId)) return;

        var session = sessionRepo.findByIdForUpdate(sessionId).orElse(null);
        if (session == null) return;

        if (session.getStatus() != SessionStatus.CHARGING) {
            eventsIgnored.increment();
            return;
        }

        session.updateProgress(deliveredKwh, socPercent);

        if (session.targetReached(deliveredKwh, socPercent)) {
            applyTransition(session, SessionStatus.COMPLETED,
                    SessionStatus.TransitionTrigger.TARGET_REACHED, null, causationId);
            eventPublisher.publishChargingCompleted(session, correlationId, causationId);
            timeToCharging.record(
                    java.time.Duration.between(session.getCreatedAt(),
                            session.getStartedAt() != null ? session.getStartedAt() : Instant.now()));
        }

        sessionRepo.save(session);
    }

    // ================================================================
    // Confirm step (S4)
    // ================================================================

    /**
     * Called after RESERVED. Calls Grid to confirm the reservation.
     * On success: RESERVED -> CHARGING.
     * On expiry: RESERVED -> WAITING + re-request.
     * On Grid unavailable: stays RESERVED; scheduler re-drives.
     * This runs in a separate TX from the allocation.created handler
     * so the session row is committed first (crash-safe re-drive).
     */
    @Transactional
    public void confirmReservationStep(ChargingSession session, UUID correlationId, UUID causationId) {
        if (session.getStatus() != SessionStatus.RESERVED || session.getReservationId() == null) return;

        var outcome = gridClient.confirm(session.getReservationId());
        switch (outcome) {
            case CONFIRMED -> {
                applyTransition(session, SessionStatus.CHARGING,
                        SessionStatus.TransitionTrigger.CONFIRM_OK, null, causationId);
                eventPublisher.publishChargingStarted(session, correlationId, causationId);
                sessionRepo.save(session);
                log.info("Session {} CHARGING after confirm", session.getSessionId());
            }
            case EXPIRED -> {
                applyTransition(session, SessionStatus.WAITING,
                        SessionStatus.TransitionTrigger.CONFIRM_EXPIRED, "RESERVATION_EXPIRED", causationId);
                eventPublisher.publishChargingRequested(session, correlationId);
                sessionRepo.save(session);
                log.info("Session {} back to WAITING (reservation expired on confirm)", session.getSessionId());
            }
            case RELEASED -> {
                applyTransition(session, SessionStatus.WAITING,
                        SessionStatus.TransitionTrigger.RESERVATION_RELEASED, "RESERVATION_RELEASED", causationId);
                eventPublisher.publishChargingRequested(session, correlationId);
                sessionRepo.save(session);
            }
            case GRID_UNAVAILABLE -> {
                // Stay RESERVED; scheduler will retry
                log.warn("Grid unavailable during confirm for session {}; will retry", session.getSessionId());
            }
        }
    }

    // ================================================================
    // Scheduler-driven re-drives (called from SessionScheduler)
    // ================================================================

    @Transactional
    public void reDriveReservedSession(UUID sessionId) {
        var session = sessionRepo.findByIdForUpdate(sessionId).orElse(null);
        if (session == null || session.getStatus() != SessionStatus.RESERVED) return;
        confirmReservationStep(session, UUID.randomUUID(), null);
    }

    @Transactional
    public void checkPauseGrace(UUID sessionId, long pauseGraceSec, long pauseTimeoutSec) {
        var session = sessionRepo.findByIdForUpdate(sessionId).orElse(null);
        if (session == null || session.getStatus() != SessionStatus.PAUSED) return;

        var pausedAt = session.getPausedAt();
        if (pausedAt == null) return;
        var now = Instant.now();
        var secondsPaused = java.time.Duration.between(pausedAt, now).toSeconds();

        if (secondsPaused >= pauseTimeoutSec) {
            var previousStatus = session.getStatus().name();
            applyTransition(session, SessionStatus.FAILED,
                    SessionStatus.TransitionTrigger.PAUSE_TIMEOUT, "PAUSE_TIMEOUT", null);
            eventPublisher.publishChargingFailed(session, "PAUSE_TIMEOUT", previousStatus, UUID.randomUUID(), null);
            sessionRepo.save(session);
        } else if (secondsPaused >= pauseGraceSec) {
            applyTransition(session, SessionStatus.WAITING,
                    SessionStatus.TransitionTrigger.PAUSE_GRACE_ELAPSED, "PAUSE_GRACE_ELAPSED", null);
            eventPublisher.publishChargingRequested(session, UUID.randomUUID());
            sessionRepo.save(session);
        }
    }

    @Transactional
    public void checkDeparture(UUID sessionId) {
        var session = sessionRepo.findByIdForUpdate(sessionId).orElse(null);
        if (session == null || session.getStatus().isTerminal()) return;
        if (session.getDepartureAt().isBefore(Instant.now())) {
            var previousStatus = session.getStatus().name();
            applyTransition(session, SessionStatus.FAILED,
                    SessionStatus.TransitionTrigger.DEPARTURE_PASSED, "DEPARTURE_PASSED", null);
            eventPublisher.publishChargingFailed(session, "DEPARTURE_PASSED", previousStatus, UUID.randomUUID(), null);
            sessionRepo.save(session);
        }
    }

    // ================================================================
    // Helpers
    // ================================================================

    private void applyTransition(ChargingSession session, SessionStatus to,
                                  SessionStatus.TransitionTrigger trigger, String reason, UUID causationId) {
        var t = session.transition(to, trigger, reason, causationId);
        transitionRepo.save(t);
        Counter.builder("gridpulse_session_transitions_total")
                .tag("from", t.getFromStatus() != null ? t.getFromStatus() : "none")
                .tag("to", t.getToStatus())
                .register(meterRegistry)
                .increment();
    }

    /** Returns true if this is the first time we see this eventId (safe to process). */
    private boolean dedup(UUID eventId) {
        if (processedEventRepo.existsByIdConsumerAndIdEventId(CONSUMER, eventId)) {
            if (dupMeters != null) dupMeters.counter("gridpulse_events_duplicate_total", "consumer", CONSUMER).increment();
            eventsIgnored.increment();
            return false;
        }
        processedEventRepo.save(new ProcessedEvent(CONSUMER, eventId));
        return true;
    }
}
