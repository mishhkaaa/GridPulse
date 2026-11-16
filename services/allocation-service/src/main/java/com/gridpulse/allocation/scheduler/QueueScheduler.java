package com.gridpulse.allocation.scheduler;

import com.gridpulse.allocation.service.AllocationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Periodic queue evaluation (tick-based retry for waiting requests).
 * Runs every 10 seconds (configurable).
 * Doc: docs/services/allocation-service.md §12
 */
@Component
public class QueueScheduler {

    private static final Logger log = LoggerFactory.getLogger(QueueScheduler.class);

    private final AllocationService allocationService;

    public QueueScheduler(AllocationService allocationService) {
        this.allocationService = allocationService;
    }

    @Scheduled(fixedDelayString = "${gridpulse.allocation.queue.tick-interval-ms:10000}")
    public void tickQueue() {
        try {
            allocationService.reEvaluateQueue("tick");
        } catch (Exception e) {
            log.error("Queue scheduler error: {}", e.getMessage(), e);
        }
    }
}
