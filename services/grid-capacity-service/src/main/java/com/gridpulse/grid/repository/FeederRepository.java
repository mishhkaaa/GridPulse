package com.gridpulse.grid.repository;

import com.gridpulse.grid.domain.Feeder;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;
import java.util.UUID;

public interface FeederRepository extends JpaRepository<Feeder, UUID> {

    /**
     * Acquires a pessimistic write lock (FOR UPDATE) on the feeder row.
     * This is the core serialization mechanism for INV-1 (ADR-0004).
     * All writes to reserved_kw must use this method first.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT f FROM Feeder f WHERE f.feederId = :feederId")
    Optional<Feeder> findByIdForUpdate(@Param("feederId") UUID feederId);

    Optional<Feeder> findByName(String name);

    boolean existsByName(String name);
}
