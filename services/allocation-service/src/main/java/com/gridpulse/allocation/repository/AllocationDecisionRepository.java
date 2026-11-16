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
}
