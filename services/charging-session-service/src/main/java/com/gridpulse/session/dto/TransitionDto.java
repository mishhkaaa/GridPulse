package com.gridpulse.session.dto;

import com.gridpulse.session.domain.SessionTransition;
import java.time.Instant;
import java.util.UUID;

public record TransitionDto(
        String fromStatus,
        String toStatus,
        String trigger,
        String reason,
        UUID causationId,
        Instant at
) {
    public static TransitionDto from(SessionTransition t) {
        return new TransitionDto(t.getFromStatus(), t.getToStatus(),
                t.getTrigger(), t.getReason(), t.getCausationId(), t.getAt());
    }
}
