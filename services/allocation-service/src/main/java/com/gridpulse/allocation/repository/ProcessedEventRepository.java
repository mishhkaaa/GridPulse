package com.gridpulse.allocation.repository;

import com.gridpulse.allocation.domain.ProcessedEvent;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface ProcessedEventRepository extends JpaRepository<ProcessedEvent, ProcessedEvent.ProcessedEventId> {

    boolean existsByIdConsumerAndIdEventId(String consumer, UUID eventId);
}
