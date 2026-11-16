package com.gridpulse.session.scheduler;

import com.gridpulse.session.repository.ChargingSessionRepository;
import com.gridpulse.session.service.SessionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

/**
 * Scheduled session re-drives:
 * - Re-drive RESERVED sessions (confirm retry after crash)
 * - Check PAUSED sessions for grace expiry / timeout
 * - Expire sessions past departure deadline
 */
@Component
public class SessionScheduler {

    private static final Logger log = LoggerFactory.getLogger(SessionScheduler.class);

    private final ChargingSessionRepository sessionRepo;
    private final SessionService sessionService;

    @Value("${gridpulse.session.pause-grace-sec:120}")
    private long pauseGraceSec;

    @Value("${gridpulse.session.pause-timeout-sec:600}")
    private long pauseTimeoutSec;

    public SessionScheduler(ChargingSessionRepository sessionRepo, SessionService sessionService) {
        this.sessionRepo = sessionRepo;
        this.sessionService = sessionService;
    }

    /** Re-drive RESERVED sessions that haven't confirmed yet. */
    @Scheduled(fixedDelayString = "${gridpulse.session.schedulers.reserved-recheck-sec:30}000")
    public void reDriveReserved() {
        var sessions = sessionRepo.findReserved();
        for (var s : sessions) {
            try {
                sessionService.reDriveReservedSession(s.getSessionId());
            } catch (Exception e) {
                log.warn("Re-drive failed for session {}: {}", s.getSessionId(), e.getMessage());
            }
        }
        if (!sessions.isEmpty()) log.debug("Re-drove {} RESERVED sessions", sessions.size());
    }

    /** Check PAUSED sessions for grace elapsed / pause timeout. */
    @Scheduled(fixedDelayString = "10000")
    public void checkPausedSessions() {
        var before = Instant.now().minus(1, ChronoUnit.SECONDS);
        var paused = sessionRepo.findPausedBefore(before);
        for (var s : paused) {
            try {
                sessionService.checkPauseGrace(s.getSessionId(), pauseGraceSec, pauseTimeoutSec);
            } catch (Exception e) {
                log.warn("Pause check failed for session {}: {}", s.getSessionId(), e.getMessage());
            }
        }
    }

    /** Fail non-terminal sessions past their departure. */
    @Scheduled(fixedDelayString = "${gridpulse.session.schedulers.departure-check-sec:60}000")
    public void checkDepartures() {
        var pastDeparture = sessionRepo.findPastDeparture(Instant.now());
        for (var s : pastDeparture) {
            try {
                sessionService.checkDeparture(s.getSessionId());
            } catch (Exception e) {
                log.warn("Departure check failed for session {}: {}", s.getSessionId(), e.getMessage());
            }
        }
        if (!pastDeparture.isEmpty()) log.info("Checked {} past-departure sessions", pastDeparture.size());
    }
}
