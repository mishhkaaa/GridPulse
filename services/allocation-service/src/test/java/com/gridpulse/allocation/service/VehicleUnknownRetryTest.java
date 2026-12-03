package com.gridpulse.allocation.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.gridpulse.allocation.client.GridCapacityClient;
import com.gridpulse.allocation.client.StationClient;
import com.gridpulse.allocation.domain.AllocationRequest;
import com.gridpulse.allocation.event.AllocationEventPublisher;
import com.gridpulse.allocation.repository.*;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * Regression: an unknown vehicle used to be rejected as retryable forever, and every queue tick published another allocation.rejected.
 * Now: retry only within a bounded grace period (the vehicle read model can lag vehicle.registered), then a FINAL rejection;
 * and an unchanged retryable rejection of an already-waiting request is announced once, not on every re-evaluation.
 */
class VehicleUnknownRetryTest {
    AllocationRequestRepository requestRepo = mock(AllocationRequestRepository.class);
    AllocationDecisionRepository decisionRepo = mock(AllocationDecisionRepository.class);
    VehicleProfileRepository vehicleRepo = mock(VehicleProfileRepository.class);
    AllocationEventPublisher publisher = mock(AllocationEventPublisher.class);
    PolicyService policyService = mock(PolicyService.class);
    AllocationService service;

    @BeforeEach
    void setUp() {
        var snap = mock(PolicyService.PolicySnapshot.class);
        when(snap.minChargePowerKw()).thenReturn(BigDecimal.ONE);
        when(policyService.getPolicy()).thenReturn(snap);
        when(vehicleRepo.findById(any())).thenReturn(Optional.empty());
        service = new AllocationService(requestRepo, decisionRepo, vehicleRepo, mock(ChargerProfileRepository.class),
                mock(ProcessedEventRepository.class), publisher, mock(GridCapacityClient.class), mock(StationClient.class),
                policyService, new SimpleMeterRegistry());
        ReflectionTestUtils.setField(service, "vehicleUnknownGraceSec", 60L);
    }

    AllocationRequest request() {
        return AllocationRequest.create(UUID.randomUUID(), UUID.randomUUID(), null, new BigDecimal("20"), new BigDecimal("80"),
                Instant.now().plusSeconds(7200), 1);
    }

    @Test
    void anUnknownVehicleIsRetriedFirstAndAnnouncedOnce() {
        var req = request();
        service.evaluateRequest(req, UUID.randomUUID(), null);
        assertThat(req.getState()).isEqualTo(AllocationRequest.State.WAITING);
        verify(publisher, times(1)).publishAllocationRejected(any(), anyInt(), eq("VEHICLE_UNKNOWN"), eq(true), any(), any());

        // queue ticks re-evaluate the same waiting request: no new decision, no new event
        service.evaluateRequest(req, UUID.randomUUID(), null);
        service.evaluateRequest(req, UUID.randomUUID(), null);
        verify(publisher, times(1)).publishAllocationRejected(any(), anyInt(), any(), eq(true), any(), any());
    }

    @Test
    void waitingTimeSpentWhileAllocationWasDownDoesNotCountAsGrace() {
        var req = request();
        service.evaluateRequest(req, UUID.randomUUID(), null);
        // the request has been waiting for 10 minutes, but this process only started 5 seconds ago (it was down / replaying its Kafka backlog)
        ReflectionTestUtils.setField(req, "waitingSince", Instant.now().minusSeconds(600));
        ReflectionTestUtils.setField(service, "startedAt", Instant.now().minusSeconds(5));
        service.evaluateRequest(req, UUID.randomUUID(), null);
        assertThat(req.getState()).isEqualTo(AllocationRequest.State.WAITING);
        verify(publisher, never()).publishAllocationRejected(any(), anyInt(), any(), eq(false), any(), any());
        // once the process has been up for longer than the grace period, the same request is finally rejected
        ReflectionTestUtils.setField(service, "startedAt", Instant.now().minusSeconds(61));
        service.evaluateRequest(req, UUID.randomUUID(), null);
        assertThat(req.getState()).isEqualTo(AllocationRequest.State.ABORTED);
    }

    @Test
    void anUnknownVehicleBecomesAFinalRejectionAfterTheGracePeriod() {
        var req = request();
        service.evaluateRequest(req, UUID.randomUUID(), null);                       // waiting since now
        ReflectionTestUtils.setField(req, "waitingSince", Instant.now().minusSeconds(61));
        ReflectionTestUtils.setField(service, "startedAt", Instant.now().minusSeconds(120));
        service.evaluateRequest(req, UUID.randomUUID(), null);
        assertThat(req.getState()).isEqualTo(AllocationRequest.State.ABORTED);
        verify(publisher).publishAllocationRejected(any(), anyInt(), eq("VEHICLE_UNKNOWN"), eq(false), any(), any());
        // the only retryable announcement is the first one, made before the grace period ran out
        verify(publisher, times(1)).publishAllocationRejected(any(), anyInt(), any(), eq(true), any(), any());
    }
}
