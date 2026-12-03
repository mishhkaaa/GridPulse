package com.gridpulse.grid.scheduler;

import com.gridpulse.grid.domain.Reservation;
import com.gridpulse.grid.event.GridEventPublisher;
import com.gridpulse.grid.repository.FeederRepository;
import com.gridpulse.grid.repository.ReservationRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.UUID;

/**
 * Sweeps HELD reservations past their expiry time and releases them.
 * Runs every 5 seconds (configurable). Uses SKIP LOCKED so multiple
 * instances can run safely without stepping on each other.
 * Doc: docs/architecture/05-consistency-and-transactions.md §2.3
 */
@Component
public class ReservationExpiryScheduler {

    private static final Logger log = LoggerFactory.getLogger(ReservationExpiryScheduler.class);

    @jakarta.persistence.PersistenceContext
    private jakarta.persistence.EntityManager em;

    private final ReservationRepository reservationRepo;
    private final FeederRepository feederRepo;
    private final GridEventPublisher eventPublisher;
    private final Counter expiredCounter;

    @Value("${gridpulse.grid.reservation.expiry-sweep-batch-size:100}")
    private int batchSize;

    public ReservationExpiryScheduler(ReservationRepository reservationRepo,
                                       FeederRepository feederRepo,
                                       GridEventPublisher eventPublisher,
                                       MeterRegistry meterRegistry) {
        this.reservationRepo = reservationRepo;
        this.feederRepo = feederRepo;
        this.eventPublisher = eventPublisher;
        this.expiredCounter = Counter.builder("gridpulse_reservation_operations_total")
                .tag("op", "expire").tag("result", "swept")
                .register(meterRegistry);
    }

    @Scheduled(fixedDelayString = "${gridpulse.grid.reservation.expiry-sweep-interval-ms:5000}")
    @Transactional
    public void sweepExpiredReservations() {
        var now = Instant.now();
        var expired = reservationRepo.findAllExpiredHeld(now, PageRequest.of(0, batchSize));

        for (var reservation : expired) {
            expireReservation(reservation, now);
        }

        if (!expired.isEmpty()) {
            log.info("Expiry sweep released {} reservations", expired.size());
        }
    }

    private void expireReservation(Reservation reservation, Instant now) {
        var feederOpt = feederRepo.findByIdForUpdate(reservation.getFeederId());
        if (feederOpt.isEmpty()) {
            log.warn("Feeder {} not found during expiry sweep for reservation {}",
                    reservation.getFeederId(), reservation.getReservationId());
            return;
        }
        var feeder = feederOpt.get();
        // The candidate list was read before the feeder lock: re-read under the lock and skip if it was confirmed/released meanwhile.
        em.refresh(reservation);
        if (reservation.getStatus() != Reservation.Status.HELD || !reservation.isExpired(now)) {
            log.debug("Reservation {} changed before the sweeper got the feeder lock, skipping", reservation.getReservationId());
            return;
        }
        feeder.subtractReserved(reservation.getGrantedKw());
        reservation.release(Reservation.ReleaseReason.EXPIRED, now);
        reservationRepo.save(reservation);
        feederRepo.save(feeder);
        eventPublisher.publishReservationReleased(reservation, UUID.randomUUID());
        expiredCounter.increment();
        log.debug("Expired reservation {} on feeder {}, released {}kW",
                reservation.getReservationId(), reservation.getFeederId(), reservation.getGrantedKw());
    }
}
