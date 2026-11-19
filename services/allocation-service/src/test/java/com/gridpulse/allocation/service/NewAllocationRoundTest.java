package com.gridpulse.allocation.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.gridpulse.allocation.client.GridCapacityClient;
import com.gridpulse.allocation.client.StationClient;
import com.gridpulse.allocation.domain.AllocationDecision;
import com.gridpulse.allocation.domain.AllocationRequest;
import com.gridpulse.allocation.event.AllocationEventPublisher;
import com.gridpulse.allocation.repository.*;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * Regression (found by the grid-kill chaos run): a session that lost its reservation asks for round N+1 (charging.requested with a higher attempt).
 * The stored AllocationRequest used to keep round N and its old state, so Allocation decided for round N, Session discarded the answer as stale and the
 * session waited until its departure passed. The request must move to the new round.
 */
class NewAllocationRoundTest {
    @Test
    void aHigherAttemptMovesTheStoredRequestToTheNewRoundAndAnswersForThatRound() {
        var requestRepo = mock(AllocationRequestRepository.class);
        var decisionRepo = mock(AllocationDecisionRepository.class);
        var vehicleRepo = mock(VehicleProfileRepository.class);
        var publisher = mock(AllocationEventPublisher.class);
        var policyService = mock(PolicyService.class);
        var snap = mock(PolicyService.PolicySnapshot.class);
        when(snap.minChargePowerKw()).thenReturn(BigDecimal.ONE);
        when(policyService.getPolicy()).thenReturn(snap);
        when(vehicleRepo.findById(any())).thenReturn(Optional.empty());     // keeps the evaluation short: a retryable rejection for the round it decides
        when(requestRepo.save(any())).thenAnswer(i -> i.getArgument(0));
        var service = new AllocationService(requestRepo, decisionRepo, vehicleRepo, mock(ChargerProfileRepository.class), mock(ProcessedEventRepository.class),
                publisher, mock(GridCapacityClient.class), mock(StationClient.class), policyService, new SimpleMeterRegistry());
        ReflectionTestUtils.setField(service, "vehicleUnknownGraceSec", 60L);

        var session = UUID.randomUUID();
        var vehicle = UUID.randomUUID();
        var round1 = AllocationRequest.create(session, vehicle, null, new BigDecimal("20"), new BigDecimal("80"), Instant.now().plusSeconds(3600), 1);
        round1.markAllocated();                                              // round 1 ended with a CREATED allocation
        var old = AllocationDecision.created(UUID.randomUUID(), session, 1, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                new BigDecimal("7"), new BigDecimal("7"), new BigDecimal("10"));
        when(requestRepo.findById(session)).thenReturn(Optional.of(round1));
        when(decisionRepo.findBySessionIdAndAttempt(session, 2)).thenReturn(Optional.empty());
        when(decisionRepo.findBySessionIdOrderByAttemptDesc(session)).thenReturn(List.of(old));

        service.handleChargingRequested(UUID.randomUUID(), session, vehicle, null, new BigDecimal("20"), new BigDecimal("80"), Instant.now().plusSeconds(3600), 2, UUID.randomUUID());

        assertThat(round1.getAttempt()).isEqualTo(2);
        assertThat(round1.getTryNo()).isEqualTo(1);
        verify(publisher).publishAllocationRejected(eq(session), eq(2), eq("VEHICLE_UNKNOWN"), eq(true), any(), any());   // answered for round 2, never for round 1
    }
}
