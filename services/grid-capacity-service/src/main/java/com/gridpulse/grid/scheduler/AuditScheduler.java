package com.gridpulse.grid.scheduler;

import com.gridpulse.grid.service.GridCapacityService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Periodic audit: recomputes committed kW from reservation rows and
 * compares with the stored counter. Any mismatch is a P0 defect (INV-1 violated).
 * Doc: docs/services/grid-capacity-service.md §9
 */
@Component
public class AuditScheduler {

    private static final Logger log = LoggerFactory.getLogger(AuditScheduler.class);

    private final GridCapacityService gridService;
    private final Counter violationCounter;

    public AuditScheduler(GridCapacityService gridService, MeterRegistry meterRegistry) {
        this.gridService = gridService;
        this.violationCounter = Counter.builder("gridpulse_capacity_violations_total")
                .description("Feeder audit inconsistencies detected (P0 defect if > 0)")
                .register(meterRegistry);
    }

    @Scheduled(fixedDelayString = "${gridpulse.grid.audit.interval-sec:300}000")
    public void runAudit() {
        try {
            var feeders = gridService.listFeeders(0, 200);
            var inconsistentCount = 0;
            for (var feeder : feeders.getContent()) {
                var audit = gridService.auditFeeder(feeder.feederId());
                if (!audit.consistent()) {
                    inconsistentCount++;
                    violationCounter.increment();
                    log.error("AUDIT P0: feeder {} stored={}kW recomputed={}kW capacity={}kW",
                            feeder.feederId(), audit.storedCommittedKw(),
                            audit.recomputedCommittedKw(), audit.capacityKw());
                }
            }
            if (inconsistentCount == 0) {
                log.info("Audit OK: {} feeders all consistent", feeders.getTotalElements());
            }
        } catch (Exception e) {
            log.error("Audit scheduler error: {}", e.getMessage(), e);
        }
    }
}
