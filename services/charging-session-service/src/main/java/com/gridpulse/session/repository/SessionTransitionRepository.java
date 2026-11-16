package com.gridpulse.session.repository;

import com.gridpulse.session.domain.SessionTransition;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

public interface SessionTransitionRepository extends JpaRepository<SessionTransition, Long> {
    List<SessionTransition> findBySessionIdOrderByAt(UUID sessionId);
}
