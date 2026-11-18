package com.gridpulse.grid.repository;

import com.gridpulse.grid.domain.CapacityChange;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface CapacityChangeRepository extends JpaRepository<CapacityChange, UUID> {

    Page<CapacityChange> findByFeederId(UUID feederId, Pageable pageable);
}
