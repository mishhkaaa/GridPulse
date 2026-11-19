package com.gridpulse.grid.repository;

import com.gridpulse.grid.domain.Reservation;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface ReservationRepository extends JpaRepository<Reservation, UUID> {

    Optional<Reservation> findByRequestId(UUID requestId);

    /** Feeder id only (no entity load): lets callers take the feeder lock BEFORE they read the reservation's state. */
    @Query("SELECT r.feederId FROM Reservation r WHERE r.reservationId = :id")
    Optional<UUID> findFeederIdById(@Param("id") UUID id);

    @Query("SELECT r FROM Reservation r WHERE r.sessionId = :sessionId AND r.status IN ('HELD','CONFIRMED')")
    Optional<Reservation> findActiveBySessionId(@Param("sessionId") UUID sessionId);

    @Query("""
        SELECT r FROM Reservation r
        WHERE r.feederId = :feederId
          AND r.status = 'HELD'
          AND r.expiresAt <= :now
        ORDER BY r.createdAt ASC
        """)
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    List<Reservation> findExpiredHeld(@Param("feederId") UUID feederId, @Param("now") Instant now, Pageable pageable);

    @Query("""
        SELECT r FROM Reservation r
        WHERE r.status = 'HELD'
          AND r.expiresAt <= :now
        ORDER BY r.createdAt ASC
        """)
    List<Reservation> findAllExpiredHeld(@Param("now") Instant now, Pageable pageable);

    @Query("""
        SELECT COALESCE(SUM(r.grantedKw), 0)
        FROM Reservation r
        WHERE r.feederId = :feederId
          AND r.status IN ('HELD','CONFIRMED')
        """)
    BigDecimal sumActiveGrantedKw(@Param("feederId") UUID feederId);

    @Query("""
        SELECT r FROM Reservation r
        WHERE r.feederId = :feederId
          AND r.status IN ('HELD','CONFIRMED')
        ORDER BY r.priority ASC, r.createdAt DESC
        """)
    List<Reservation> findActiveByFeederIdOrderedForCurtailment(@Param("feederId") UUID feederId);

    Page<Reservation> findByFeederId(UUID feederId, Pageable pageable);

    Page<Reservation> findBySessionId(UUID sessionId, Pageable pageable);

    Page<Reservation> findByStatus(Reservation.Status status, Pageable pageable);

    Page<Reservation> findByFeederIdAndStatus(UUID feederId, Reservation.Status status, Pageable pageable);

    Page<Reservation> findBySessionIdAndStatus(UUID sessionId, Reservation.Status status, Pageable pageable);

    @Query("SELECT r FROM Reservation r WHERE r.sessionId = :sessionId AND r.reservationId = :reservationId")
    Optional<Reservation> findByReservationIdAndSessionId(
            @Param("reservationId") UUID reservationId,
            @Param("sessionId") UUID sessionId);
}
