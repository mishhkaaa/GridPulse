package com.gridpulse.allocation.api;

import com.gridpulse.allocation.domain.AllocationDecision;
import com.gridpulse.allocation.domain.AllocationRequest;
import com.gridpulse.allocation.dto.*;
import com.gridpulse.allocation.repository.AllocationDecisionRepository;
import com.gridpulse.allocation.repository.AllocationRequestRepository;
import com.gridpulse.allocation.service.PolicyService;
import jakarta.validation.Valid;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1")
public class AllocationController {

    private final AllocationDecisionRepository decisionRepo;
    private final AllocationRequestRepository requestRepo;
    private final PolicyService policyService;

    public AllocationController(AllocationDecisionRepository decisionRepo,
                                 AllocationRequestRepository requestRepo,
                                 PolicyService policyService) {
        this.decisionRepo = decisionRepo;
        this.requestRepo = requestRepo;
        this.policyService = policyService;
    }

    @GetMapping("/allocations")
    public ResponseEntity<PageResponse<AllocationDto>> listAllocations(
            @RequestParam(required = false) UUID sessionId,
            @RequestParam(required = false) String outcome,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {

        Page<AllocationDecision> results;
        var pageable = PageRequest.of(page, size);
        if (sessionId != null) {
            results = decisionRepo.findBySessionId(sessionId, pageable);
        } else if (outcome != null) {
            results = decisionRepo.findByOutcome(AllocationDecision.Outcome.valueOf(outcome), pageable);
        } else {
            results = decisionRepo.findAll(pageable);
        }
        return ResponseEntity.ok(PageResponse.from(results.map(this::toDto)));
    }

    @GetMapping("/allocations/{allocationId}")
    public ResponseEntity<AllocationDto> getAllocation(@PathVariable UUID allocationId) {
        return decisionRepo.findById(allocationId)
                .map(d -> ResponseEntity.ok(toDto(d)))
                .orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/allocations/queue")
    public ResponseEntity<QueueResponse> getQueue() {
        var items = requestRepo.findQueuedOrderedByPriority().stream()
                .map(this::toQueuedDto)
                .toList();
        return ResponseEntity.ok(new QueueResponse(items));
    }

    @GetMapping("/policy")
    public ResponseEntity<PolicyDto> getPolicy() {
        return ResponseEntity.ok(toDto(policyService.getPolicy()));
    }

    @PutMapping("/policy")
    public ResponseEntity<PolicyDto> updatePolicy(@Valid @RequestBody PolicyDto req) {
        var updated = policyService.updatePolicy(fromDto(req));
        return ResponseEntity.ok(toDto(updated));
    }

    // --- Mappers ---

    private AllocationDto toDto(AllocationDecision d) {
        return new AllocationDto(
                d.getAllocationId(), d.getSessionId(), d.getAttempt(),
                d.getOutcome().name(), d.getRejectionReason(),
                d.getChargerId(), d.getFeederId(), d.getReservationId(),
                d.getProposedKw(), d.getGrantedKw(), d.getEnergyRequestedKwh(),
                d.getAlgorithmVersion(), d.getDecidedAt());
    }

    private QueuedRequestDto toQueuedDto(AllocationRequest r) {
        return new QueuedRequestDto(
                r.getSessionId(), r.getAttempt(),
                r.getPriorityScore() != null ? r.getPriorityScore().doubleValue() : 0.0,
                r.getWaitingSince(), r.getDepartureAt(), r.getLastRejection());
    }

    private PolicyDto toDto(PolicyService.PolicySnapshot p) {
        return new PolicyDto(p.algorithm(), p.urgencyWeight(), p.priorityClassWeight(),
                p.waitTimeWeight(), p.minChargePowerKw(), p.reservationTtlSec(),
                p.maxAttempts(), p.retryTickSec());
    }

    private PolicyService.PolicySnapshot fromDto(PolicyDto d) {
        return new PolicyService.PolicySnapshot(d.algorithm(), d.urgencyWeight(),
                d.priorityClassWeight(), d.waitTimeWeight(), d.minChargePowerKw(),
                d.reservationTtlSec(), d.maxAttempts(), d.retryTickSec());
    }
}
