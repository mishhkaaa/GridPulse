package com.gridpulse.grid.repository;

import com.gridpulse.grid.domain.ProcessedEvent;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.UUID;

public interface ProcessedEventRepository extends JpaRepository<ProcessedEvent, ProcessedEvent.ProcessedEventId> {

    boolean existsByIdConsumerAndIdEventId(String consumer, UUID eventId);

    @Modifying
    @Transactional
    @Query("DELETE FROM ProcessedEvent pe WHERE pe.processedAt < :before")
    int deleteOlderThan(@Param("before") Instant before);
}
