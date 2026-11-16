package com.gridpulse.grid.dto;

public record CapacityChangeResultDto(
        FeederDto feeder,
        boolean curtailmentApplied,
        int adjustedReservations,
        int releasedReservations
) {}
