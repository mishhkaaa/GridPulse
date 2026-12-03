package com.gridpulse.allocation.service;

import com.gridpulse.allocation.algorithm.AllocationAlgorithm;
import com.gridpulse.allocation.algorithm.AllocationProposal;
import com.gridpulse.allocation.client.GridCapacityClient;
import com.gridpulse.allocation.client.StationClient;
import com.gridpulse.allocation.domain.*;
import com.gridpulse.allocation.event.AllocationEventPublisher;
import com.gridpulse.allocation.repository.*;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Core Allocation Service orchestrator.
 * Consumes charging.requested -> runs algorithm -> claims charger -> reserves capacity -> publishes outcome.
 * Doc: docs/services/allocation-service.md §6
 * Doc: docs/architecture/05-consistency-and-transactions.md §2.5
 */
@Service
public class AllocationService {

    private static final Logger log = LoggerFactory.getLogger(AllocationService.class);

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private io.micrometer.core.instrument.MeterRegistry dupMeters;
    private static final String CONSUMER = "allocation-service";

    private final AllocationRequestRepository requestRepo;
    private final AllocationDecisionRepository decisionRepo;
    private final VehicleProfileRepository vehicleRepo;
    private final ChargerProfileRepository chargerRepo;
    private final ProcessedEventRepository processedEventRepo;
    private final AllocationEventPublisher eventPublisher;
    private final GridCapacityClient gridClient;
    private final StationClient stationClient;
    private final PolicyService policyService;

    private final Counter allocationCreatedCounter;
    private final Counter allocationRejectedRetryableCounter;
    private final Counter allocationRejectedFinalCounter;
    private final Timer allocationDurationTimer;

    /** When this process started: the VEHICLE_UNKNOWN grace never counts time before it (see evaluateRequest). */
    private final Instant startedAt = Instant.now();

    @Value("${gridpulse.allocation.vehicle-unknown-grace-sec:60}")
    private long vehicleUnknownGraceSec;

    @Value("${gridpulse.allocation.max-claim-attempts:25}")
    private int maxClaimAttempts;

    @Value("${gridpulse.allocation.queue.batch-size:20}")
    private int queueBatchSize;

    public AllocationService(AllocationRequestRepository requestRepo,
                              AllocationDecisionRepository decisionRepo,
                              VehicleProfileRepository vehicleRepo,
                              ChargerProfileRepository chargerRepo,
                              ProcessedEventRepository processedEventRepo,
                              AllocationEventPublisher eventPublisher,
                              GridCapacityClient gridClient,
                              StationClient stationClient,
                              PolicyService policyService,
                              MeterRegistry meterRegistry) {
        this.requestRepo = requestRepo;
        this.decisionRepo = decisionRepo;
        this.vehicleRepo = vehicleRepo;
        this.chargerRepo = chargerRepo;
        this.processedEventRepo = processedEventRepo;
        this.eventPublisher = eventPublisher;
        this.gridClient = gridClient;
        this.stationClient = stationClient;
        this.policyService = policyService;

        this.allocationCreatedCounter = Counter.builder("gridpulse_allocations_total")
                .tag("outcome", "CREATED").tag("reason", "").register(meterRegistry);
        this.allocationRejectedRetryableCounter = Counter.builder("gridpulse_allocations_total")
                .tag("outcome", "REJECTED_RETRYABLE").tag("reason", "").register(meterRegistry);
        this.allocationRejectedFinalCounter = Counter.builder("gridpulse_allocations_total")
                .tag("outcome", "REJECTED_FINAL").tag("reason", "").register(meterRegistry);
        this.allocationDurationTimer = Timer.builder("gridpulse_allocation_duration_seconds")
                .description("End-to-end allocation time (algorithm + claims + reserve)")
                .register(meterRegistry);

        Gauge.builder("gridpulse_allocation_queue_size", requestRepo,
                        repo -> repo.findQueuedOrderedByPriority().size())
                .description("Number of requests in PENDING or WAITING state")
                .register(meterRegistry);
    }

    // ============================================================
    // Handle incoming charging.requested event
    // ============================================================

    @Transactional
    public void handleChargingRequested(UUID eventId, UUID sessionId, UUID vehicleId,
                                         UUID stationId, BigDecimal initialSoc, BigDecimal targetSoc,
                                         Instant departureAt, int attempt, UUID correlationId) {
        // Idempotency check
        if (processedEventRepo.existsByIdConsumerAndIdEventId(CONSUMER, eventId)) {
            if (dupMeters != null) dupMeters.counter("gridpulse_events_duplicate_total", "consumer", CONSUMER).increment();
            log.debug("Event {} already processed", eventId);
            return;
        }

        // Check if this session already has a decision for this attempt
        var existingDecision = decisionRepo.findBySessionIdAndAttempt(sessionId, attempt);
        if (existingDecision.isPresent()) {
            log.debug("Session {} attempt {} already has decision {}", sessionId, attempt,
                    existingDecision.get().getOutcome());
            processedEventRepo.save(new ProcessedEvent(CONSUMER, eventId));
            return;
        }

        // Check if higher attempt already processed (stale redelivery)
        var latestDecisions = decisionRepo.findBySessionIdOrderByAttemptDesc(sessionId);
        if (!latestDecisions.isEmpty() && latestDecisions.get(0).getAttempt() > attempt) {
            log.info("Ignoring stale charging.requested for session {} attempt {} (current attempt {})",
                    sessionId, attempt, latestDecisions.get(0).getAttempt());
            processedEventRepo.save(new ProcessedEvent(CONSUMER, eventId));
            return;
        }

        // If a higher attempt: abort the old allocation first
        if (!latestDecisions.isEmpty() && latestDecisions.get(0).getAttempt() < attempt) {
            abortOldAllocation(sessionId, latestDecisions.get(0));
        }

        // Upsert the allocation request
        var req = requestRepo.findById(sessionId)
                .orElseGet(() -> AllocationRequest.create(sessionId, vehicleId, stationId,
                        initialSoc, targetSoc, departureAt, attempt));
        if (attempt > req.getAttempt()) {
            // The session lost its allocation and asks for a new round. The stored request must move to that round (found by the grid-kill chaos run):
            // before, it kept attempt N and its old state, Allocation decided for round N, Session discarded that as stale, and the session waited until departure.
            req.startNewAttempt(attempt);
        }
        req = requestRepo.save(req);

        processedEventRepo.save(new ProcessedEvent(CONSUMER, eventId));

        // Run allocation asynchronously from this event commit
        // (actual allocation happens in evaluateRequest)
        evaluateRequest(req, correlationId, eventId);
    }

    // ============================================================
    // Evaluate a single request (called on event receipt and from queue tick)
    // ============================================================

    @Transactional
    public void evaluateRequest(AllocationRequest req, UUID correlationId, UUID causationId) {
        var start = System.nanoTime();
        var policy = policyService.getPolicy();
        var algorithm = new AllocationAlgorithm(policy.minChargePowerKw());

        // Check deadline
        if (req.getDepartureAt().isBefore(Instant.now())) {
            rejectFinal(req, "DEADLINE_PASSED", correlationId, causationId);
            return;
        }

        // Look up vehicle profile
        var vehicleOpt = vehicleRepo.findById(req.getVehicleId());
        if (vehicleOpt.isEmpty()) {
            log.warn("Vehicle {} not found in read model for session {}", req.getVehicleId(), req.getSessionId());
            // The vehicle read model is fed by vehicle.registered events and may lag briefly: retry for a bounded grace period only.
            // A vehicle still unknown after that is a permanent validation failure, not something to retry forever.
            // The grace only counts time in which THIS process was running: while Allocation is down (or still replaying the Kafka backlog after a
            // restart) the vehicle read model cannot be complete, so a vehicle must not be judged unknown. Found by the grid/allocation chaos runs:
            // measuring from waitingSince alone failed sessions that had waited out an Allocation outage.
            var waitedSince = req.getWaitingSince() != null ? req.getWaitingSince() : req.getCreatedAt();
            var since = waitedSince.isAfter(startedAt) ? waitedSince : startedAt;
            if (java.time.Duration.between(since, Instant.now()).getSeconds() >= vehicleUnknownGraceSec) {
                rejectFinal(req, "VEHICLE_UNKNOWN", correlationId, causationId);
            } else {
                rejectRetryable(req, "VEHICLE_UNKNOWN", correlationId, causationId);
            }
            return;
        }
        var vehicle = vehicleOpt.get();

        // Get available chargers
        var candidates = req.getStationId() != null
                ? chargerRepo.findAvailableByStation(req.getStationId())
                : chargerRepo.findAvailable();
        // The charger read model only knows station-level availability, not claims. Drop the chargers this service itself has already allocated: asking
        // Station about them costs a REST round trip each, and under load that serial cost throttled the whole allocation pipeline (stress run).
        var held = new java.util.HashSet<>(decisionRepo.findChargersHeldByActiveAllocations());
        if (!held.isEmpty()) {
            candidates = candidates.stream().filter(c -> !held.contains(c.getChargerId())).toList();
        }

        // Compute proposal
        var proposal = algorithm.compute(vehicle, req.getInitialSoc(), req.getTargetSoc(),
                req.getDepartureAt(), Instant.now(), candidates, req.getStationId());

        if (!proposal.feasible()) {
            if (proposal.retryable()) {
                rejectRetryable(req, proposal.rejectionReason(), correlationId, causationId);
            } else {
                rejectFinal(req, proposal.rejectionReason(), correlationId, causationId);
            }
            allocationDurationTimer.record(System.nanoTime() - start, java.util.concurrent.TimeUnit.NANOSECONDS);
            return;
        }

        // Try the candidate chargers in preference order (bounded by gridpulse.allocation.max-claim-attempts)
        var executed = executeReserveAndClaim(req, proposal, vehicle, candidates, policy, correlationId, causationId);
        allocationDurationTimer.record(System.nanoTime() - start, java.util.concurrent.TimeUnit.NANOSECONDS);
        if (!executed) {
            rejectRetryable(req, "NO_CAPACITY", correlationId, causationId);
        }
    }

    private boolean executeReserveAndClaim(AllocationRequest req, AllocationProposal proposal,
                                            VehicleProfile vehicle,
                                            List<com.gridpulse.allocation.domain.ChargerProfile> candidates,
                                            PolicyService.PolicySnapshot policy,
                                            UUID correlationId, UUID causationId) {
        // Try candidate chargers (S3 -> S2). The read model does not know which chargers are claimed right now, so under load the best few are
        // always taken: trying only 3 sent every later request to the slow retry queue although dozens of chargers were free (found by the stress run).
        var triedChargers = new java.util.HashSet<UUID>();
        int candidateCount = 0;

        while (candidateCount < maxClaimAttempts) {
            var chargerId = proposal.chargerId();
            if (triedChargers.contains(chargerId)) break;
            triedChargers.add(chargerId);
            candidateCount++;

            // S3: Claim charger
            GridCapacityClient.ReservationResponse reservation;
            try {
                stationClient.claim(chargerId, req.getSessionId());
            } catch (StationClient.ChargerConflictException e) {
                log.debug("Charger {} already claimed, trying next candidate", chargerId);
                // Try next candidate charger from list
                var nextCharger = candidates.stream()
                        .filter(c -> c.isAvailable() && !triedChargers.contains(c.getChargerId()))
                        .findFirst();
                if (nextCharger.isEmpty()) break;
                proposal = new AllocationProposal(true, nextCharger.get().getChargerId(),
                        nextCharger.get().getFeederId(), proposal.requestedKw(), proposal.minKw(),
                        proposal.energyRequestedKwh(), proposal.priority(), null, false);
                continue;
            } catch (StationClient.StationUnavailableException e) {
                log.warn("Station unavailable for session {}: {}", req.getSessionId(), e.getMessage());
                rejectRetryable(req, "STATION_UNAVAILABLE", correlationId, causationId);
                return true;
            }

            // S2: Reserve capacity
            var allocationId = deriveAllocationId(req.getSessionId(), req.getAttempt(), req.getTryNo());
            try {
                reservation = gridClient.reserve(
                        allocationId, req.getSessionId(), proposal.feederId(),
                        proposal.requestedKw(), proposal.minKw(), proposal.priority(),
                        policy.reservationTtlSec());
            } catch (GridCapacityClient.GridUnavailableException e) {
                // INV-9: on doubt, do not allocate; release the claim
                log.warn("Grid unavailable for session {}: {}", req.getSessionId(), e.getMessage());
                stationClient.releaseClaim(chargerId, req.getSessionId());
                rejectRetryable(req, "GRID_UNAVAILABLE", correlationId, causationId);
                return true;
            }

            if (reservation == null) {
                // INSUFFICIENT_CAPACITY — release claim and mark WAITING
                log.debug("Insufficient capacity for session {}, releasing claim", req.getSessionId());
                stationClient.releaseClaim(chargerId, req.getSessionId());
                req.incrementTryNo();
                return false;
            }

            // Success: persist decision + publish event
            persistSuccess(req, allocationId, chargerId, proposal, reservation, correlationId, causationId);
            return true;
        }

        // All chargers tried, no capacity
        return false;
    }

    @Transactional
    protected void persistSuccess(AllocationRequest req, UUID allocationId, UUID chargerId,
                                   AllocationProposal proposal,
                                   GridCapacityClient.ReservationResponse reservation,
                                   UUID correlationId, UUID causationId) {
        var decision = AllocationDecision.created(
                allocationId, req.getSessionId(), req.getAttempt(),
                chargerId, proposal.feederId(), reservation.reservationId(),
                proposal.requestedKw(), reservation.grantedKw(), proposal.energyRequestedKwh());
        decisionRepo.save(decision);

        req.markAllocated();
        requestRepo.save(req);

        eventPublisher.publishAllocationCreated(
                req.getSessionId(), allocationId, req.getVehicleId(),
                chargerRepo.findById(chargerId).map(c -> c.getStationId()).orElse(UUID.randomUUID()),
                chargerId, proposal.feederId(), reservation.reservationId(),
                reservation.grantedKw(), proposal.energyRequestedKwh(),
                reservation.expiresAt(), correlationId, causationId, req.getAttempt());

        allocationCreatedCounter.increment();
        log.info("Allocation created: session={} allocationId={} charger={} feeder={} granted={}kW",
                req.getSessionId(), allocationId, chargerId, proposal.feederId(), reservation.grantedKw());
    }

    private void rejectRetryable(AllocationRequest req, String reason, UUID correlationId, UUID causationId) {
        reject(req, reason, true, AllocationDecision.Outcome.REJECTED_RETRYABLE, correlationId, causationId);
        allocationRejectedRetryableCounter.increment();
    }

    private void rejectFinal(AllocationRequest req, String reason, UUID correlationId, UUID causationId) {
        reject(req, reason, false, AllocationDecision.Outcome.REJECTED_FINAL, correlationId, causationId);
        allocationRejectedFinalCounter.increment();
    }

    private void reject(AllocationRequest req, String reason, boolean retryable,
                         AllocationDecision.Outcome outcome, UUID correlationId, UUID causationId) {
        // A queued request that is re-evaluated and rejected for the SAME retryable reason has already been told so:
        // do not write another decision or publish another allocation.rejected on every tick (event flood).
        if (retryable && req.getState() == AllocationRequest.State.WAITING && reason.equals(req.getLastRejection())) {
            log.debug("Session {} still waiting ({}), not re-announcing", req.getSessionId(), reason);
            return;
        }
        var allocationId = deriveAllocationId(req.getSessionId(), req.getAttempt(), req.getTryNo());
        var decision = AllocationDecision.rejected(allocationId, req.getSessionId(), req.getAttempt(), outcome, reason);
        decisionRepo.save(decision);

        if (retryable) {
            req.markWaiting(reason);
        } else {
            req.markAborted();
        }
        requestRepo.save(req);

        eventPublisher.publishAllocationRejected(req.getSessionId(), req.getAttempt(),
                reason, retryable, correlationId, causationId);
        log.info("Allocation {} for session {} attempt {} reason={}",
                retryable ? "queued" : "rejected-final", req.getSessionId(), req.getAttempt(), reason);
    }

    private void abortOldAllocation(UUID sessionId, AllocationDecision old) {
        if (old.getReservationId() != null) {
            gridClient.release(old.getReservationId(), "ALLOCATION_ABORTED");
        }
        if (old.getChargerId() != null) {
            stationClient.releaseClaim(old.getChargerId(), sessionId);
        }
    }

    // ============================================================
    // Queue re-evaluation (triggered by capacity/station/charger events and tick)
    // ============================================================

    @Transactional
    public void reEvaluateQueue(String triggerReason) {
        var waiting = requestRepo.findQueuedBatch(queueBatchSize);
        if (waiting.isEmpty()) return;
        log.info("Re-evaluating queue: {} waiting requests (trigger: {})", waiting.size(), triggerReason);
        for (var req : waiting) {
            if (req.getDepartureAt().isBefore(Instant.now())) {
                rejectFinal(req, "DEADLINE_PASSED", UUID.randomUUID(), null);
                continue;
            }
            evaluateRequest(req, UUID.randomUUID(), null);
        }
    }

    // ============================================================
    // Handle terminal session events (DONE/ABORTED cleanup)
    // ============================================================

    @Transactional
    public void handleSessionTerminal(UUID eventId, UUID sessionId) {
        if (processedEventRepo.existsByIdConsumerAndIdEventId(CONSUMER + "-terminal", eventId)) {
            if (dupMeters != null) dupMeters.counter("gridpulse_events_duplicate_total", "consumer", CONSUMER + "-terminal").increment();
            return;
        }
        requestRepo.findById(sessionId).ifPresent(req -> {
            req.markDone();
            requestRepo.save(req);
        });
        processedEventRepo.save(new ProcessedEvent(CONSUMER + "-terminal", eventId));
    }

    // ============================================================
    // Helpers
    // ============================================================

    /**
     * Deterministic allocationId: UUIDv5(namespace, sessionId:attempt:tryNo)
     * This allows Allocation to replay a crash with the same requestId to Grid,
     * which makes Grid's idempotency detect the duplicate and return the same reservation.
     */
    public static UUID deriveAllocationId(UUID sessionId, int attempt, int tryNo) {
        var name = sessionId.toString() + ":" + attempt + ":" + tryNo;
        return UUID.nameUUIDFromBytes(name.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
}
