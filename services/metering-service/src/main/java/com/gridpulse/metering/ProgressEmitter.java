package com.gridpulse.metering;

import com.gridpulse.platform.messaging.EventCodec;
import com.gridpulse.platform.messaging.EventEnvelope;
import com.gridpulse.platform.messaging.OutboxWriter;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Emits the rate-limited {@code meter.progress.updated} roll-up through the transactional outbox. */
@Component
public class ProgressEmitter {
    public static final String TOPIC = "gridpulse.metering.progress.v1";

    public record ProgressPayload(UUID sessionId, UUID chargerId, UUID feederId, BigDecimal deliveredEnergyKwh, BigDecimal socPercent,
                                  BigDecimal powerKw, long lastSeq, Instant measuredAt) {}

    /** Current aggregate state of a session (row of session_meter_state). */
    public record State(UUID sessionId, UUID chargerId, UUID feederId, String status, BigDecimal energyRequestedKwh, BigDecimal deliveredEnergyKwh,
                        BigDecimal latestPowerKw, BigDecimal latestSoc, long lastSeq, Instant lastMeasuredAt, Instant lastProgressEmittedAt,
                        boolean targetNotified, boolean due) {
        boolean targetReached() { return deliveredEnergyKwh.compareTo(energyRequestedKwh) >= 0; }
    }

    private final OutboxWriter outbox;
    private final EventCodec codec;
    private final JdbcClient jdbc;

    public ProgressEmitter(OutboxWriter outbox, EventCodec codec, JdbcClient jdbc) {
        this.outbox = outbox;
        this.codec = codec;
        this.jdbc = jdbc;
    }

    /** Must run inside the caller's transaction. Returns true if an event was written. */
    public boolean emitIfDue(State s, EventEnvelope cause, boolean force) {
        if (!"ACTIVE".equals(s.status()) || s.lastSeq < 0 || s.lastMeasuredAt() == null) return false;
        boolean nudge = s.targetReached() && !s.targetNotified();
        if (!(force || s.lastProgressEmittedAt() == null || s.due() || nudge)) return false;
        ProgressPayload p = new ProgressPayload(s.sessionId(), s.chargerId(), s.feederId(), s.deliveredEnergyKwh(), s.latestSoc(),
                s.latestPowerKw(), s.lastSeq(), s.lastMeasuredAt());
        EventEnvelope e = cause != null
                ? codec.createCausedBy(cause, "meter.progress.updated", "Metering Service", "ChargingSession", s.sessionId(), p)
                : codec.create("meter.progress.updated", "Metering Service", "ChargingSession", s.sessionId(), null, p);
        outbox.write(TOPIC, s.sessionId().toString(), e);
        jdbc.sql("UPDATE session_meter_state SET last_progress_emitted_at = now(), target_notified = target_notified OR :reached WHERE session_id = :s")
                .param("reached", s.targetReached()).param("s", s.sessionId()).update();
        return true;
    }
}
