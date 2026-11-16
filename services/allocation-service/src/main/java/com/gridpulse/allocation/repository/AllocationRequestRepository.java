package com.gridpulse.allocation.repository;

import com.gridpulse.allocation.domain.AllocationRequest;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.UUID;

public interface AllocationRequestRepository extends JpaRepository<AllocationRequest, UUID> {

    @Query("SELECT r FROM AllocationRequest r WHERE r.state IN ('PENDING','WAITING') ORDER BY r.priorityScore DESC NULLS LAST, r.waitingSince ASC NULLS LAST")
    List<AllocationRequest> findQueuedOrderedByPriority();

    @Query("SELECT r FROM AllocationRequest r WHERE r.state IN ('PENDING','WAITING') ORDER BY r.priorityScore DESC NULLS LAST, r.waitingSince ASC NULLS LAST LIMIT :limit")
    List<AllocationRequest> findQueuedBatch(@Param("limit") int limit);
}
