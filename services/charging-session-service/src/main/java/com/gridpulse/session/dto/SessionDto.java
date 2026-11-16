package com.gridpulse.session.dto;

import com.gridpulse.session.domain.ChargingSession;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record SessionDto(
        UUID sessionId,
        UUID vehicleId,
        String status,
        String statusReason,
        UUID stationId,
        UUID chargerId,
        UUID feederId,
        UUID reservationId,
        BigDecimal allocatedPowerKw,
        BigDecimal energyRequestedKwh,
        BigDecimal deliveredEnergyKwh,
        BigDecimal currentSocPercent,
        BigDecimal initialSocPercent,
        BigDecimal targetSocPercent,
        Instant departureAt,
        int attempt,
        long version,
        Instant createdAt,
        Instant updatedAt,
        Instant startedAt,
        Instant endedAt
) {
    public static SessionDto from(ChargingSession s) {
        return new SessionDto(
                s.getSessionId(), s.getVehicleId(), s.getStatus().name(), s.getStatusReason(),
                s.getStationId(), s.getChargerId(), s.getFeederId(), s.getReservationId(),
                s.getAllocatedPowerKw(), s.getEnergyRequestedKwh(), s.getDeliveredEnergyKwh(),
                s.getCurrentSocPercent(), s.getInitialSocPercent(), s.getTargetSocPercent(),
                s.getDepartureAt(), s.getAttempt(), s.getVersion(),
                s.getCreatedAt(), s.getUpdatedAt(), s.getStartedAt(), s.getEndedAt());
    }
}
