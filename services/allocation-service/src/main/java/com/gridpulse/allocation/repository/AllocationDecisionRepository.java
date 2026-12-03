package com.gridpulse.allocation.repository;

import com.gridpulse.allocation.domain.AllocationDecision;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface AllocationDecisionRepository extends JpaRepository<AllocationDecision, UUID> {

    Page<AllocationDecision> findBySessionId(UUID sessionId, Pageable pageable);

    Page<AllocationDecision> findByOutcome(AllocationDecision.Outcome outcome, Pageable pageable);

    Optional<AllocationDecision> findBySessionIdAndAttempt(UUID sessionId, int attempt);

    List<AllocationDecision> findBySessionIdOrderByAttemptDesc(UUID sessionId);

    /** Chargers this service has allocated to a session whose request is still ALLOCATED (not yet DONE/ABORTED): known to be taken, no need to ask Station. */
    @org.springframework.data.jpa.repository.Query(nativeQuery = true, value = """
            SELECT d.charger_id FROM allocation_decisions d
            JOIN allocation_requests r ON r.session_id = d.session_id AND r.attempt = d.attempt
            WHERE d.outcome = 'CREATED' AND r.state = 'ALLOCATED' AND d.charger_id IS NOT NULL
            """)
    List<UUID> findChargersHeldByActiveAllocations();
}
