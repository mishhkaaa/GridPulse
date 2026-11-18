package com.gridpulse.allocation.repository;

import com.gridpulse.allocation.domain.ChargerProfile;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.UUID;

public interface ChargerProfileRepository extends JpaRepository<ChargerProfile, UUID> {

    @Query("SELECT c FROM ChargerProfile c WHERE c.status = 'AVAILABLE'")
    List<ChargerProfile> findAvailable();

    @Query("SELECT c FROM ChargerProfile c WHERE c.stationId = :stationId AND c.status = 'AVAILABLE'")
    List<ChargerProfile> findAvailableByStation(@Param("stationId") UUID stationId);

    List<ChargerProfile> findByStationId(UUID stationId);
}
