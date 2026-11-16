package com.gridpulse.session.repository;

import com.gridpulse.session.domain.ChargingSession;
import com.gridpulse.session.domain.SessionStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface ChargingSessionRepository extends JpaRepository<ChargingSession, UUID> {

    @Lock(LockModeType.OPTIMISTIC)
    @Query("SELECT s FROM ChargingSession s WHERE s.sessionId = :id")
    Optional<ChargingSession> findByIdForUpdate(@Param("id") UUID id);

    Optional<ChargingSession> findByVehicleIdAndStatusNotIn(UUID vehicleId, List<SessionStatus> statuses);

    Page<ChargingSession> findByStatus(SessionStatus status, Pageable pageable);

    Page<ChargingSession> findByVehicleId(UUID vehicleId, Pageable pageable);

    Page<ChargingSession> findByStationId(UUID stationId, Pageable pageable);

    @Query("SELECT s FROM ChargingSession s WHERE s.status NOT IN :statuses")
    Page<ChargingSession> findActive(@Param("statuses") List<SessionStatus> terminalStatuses, Pageable pageable);

    // Scheduler queries
    @Query("SELECT s FROM ChargingSession s WHERE s.status = 'RESERVED'")
    List<ChargingSession> findReserved();

    @Query("SELECT s FROM ChargingSession s WHERE s.status = 'PAUSED' AND s.pausedAt < :before")
    List<ChargingSession> findPausedBefore(@Param("before") Instant before);

    @Query("SELECT s FROM ChargingSession s WHERE s.status NOT IN ('COMPLETED','FAILED','CANCELLED') AND s.departureAt < :now")
    List<ChargingSession> findPastDeparture(@Param("now") Instant now);

    @Query("SELECT s FROM ChargingSession s WHERE s.status = 'CHARGING' AND s.stationId = :stationId")
    List<ChargingSession> findChargingByStation(@Param("stationId") UUID stationId);

    @Query("SELECT s FROM ChargingSession s WHERE s.status IN ('CHARGING','PAUSED') AND s.chargerId = :chargerId")
    List<ChargingSession> findActiveByCharger(@Param("chargerId") UUID chargerId);

    @Query("SELECT s FROM ChargingSession s WHERE s.status IN ('CHARGING','PAUSED','RESERVED') AND s.reservationId = :reservationId")
    Optional<ChargingSession> findActiveByReservationId(@Param("reservationId") UUID reservationId);
}
