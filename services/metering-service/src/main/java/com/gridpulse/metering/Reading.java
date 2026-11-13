package com.gridpulse.metering;

import com.gridpulse.platform.messaging.EventEnvelope;
import com.gridpulse.platform.messaging.NonRetryableEventException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/** One validated meter reading (contract: meter.reading.recorded v1). Energy is CUMULATIVE kWh since session start. */
public record Reading(UUID sessionId, UUID chargerId, long seq, Instant measuredAt, BigDecimal powerKw,
                      BigDecimal cumulativeEnergyKwh, BigDecimal socPercent, EventEnvelope envelope) {

    /** Thrown for readings that can never be valid: dead-lettered individually, never fails the rest of a batch. */
    public static class InvalidReadingException extends NonRetryableEventException {
        public InvalidReadingException(String message) { super("invalid reading: " + message); }
    }

    /**
     * Validates an envelope payload. Pure function (clock passed in) so it is exhaustively unit-testable.
     * Rules: required fields typed correctly; 0 <= power <= maxPowerKw; cumulative energy >= 0; 0 <= SoC <= 100; seq >= 0;
     * measuredAt not older than the retention window and not more than one day in the future (guards partition management).
     */
    public static Reading from(EventEnvelope env, Instant now, int retentionDays, double maxPowerKw) {
        if (!"meter.reading.recorded".equals(env.eventType())) {
            throw new InvalidReadingException("unexpected eventType " + env.eventType());
        }
        JsonNode p = env.payload();
        UUID session = uuid(p, "sessionId");
        UUID charger = uuid(p, "chargerId");
        long seq = number(p, "seq").longValueExact();
        BigDecimal power = number(p, "powerKw");
        BigDecimal cumulative = number(p, "cumulativeEnergyKwh");
        BigDecimal soc = number(p, "socPercent");
        Instant at;
        try {
            at = Instant.parse(text(p, "measuredAt"));
        } catch (RuntimeException e) {
            throw new InvalidReadingException("measuredAt is not an ISO-8601 UTC timestamp");
        }
        if (seq < 0) throw new InvalidReadingException("seq must be >= 0");
        if (power.signum() < 0 || power.doubleValue() > maxPowerKw) throw new InvalidReadingException("powerKw out of range 0.." + maxPowerKw);
        if (cumulative.signum() < 0) throw new InvalidReadingException("cumulativeEnergyKwh must be >= 0");
        if (soc.signum() < 0 || soc.doubleValue() > 100) throw new InvalidReadingException("socPercent out of range 0..100");
        if (at.isBefore(now.minus(Duration.ofDays(retentionDays)))) throw new InvalidReadingException("measuredAt older than the " + retentionDays + "-day retention window");
        if (at.isAfter(now.plus(Duration.ofDays(1)))) throw new InvalidReadingException("measuredAt more than 1 day in the future");
        return new Reading(session, charger, seq, at, power.setScale(3, RoundingMode.HALF_UP), cumulative.setScale(4, RoundingMode.HALF_UP),
                soc.setScale(2, RoundingMode.HALF_UP), env);
    }

    private static UUID uuid(JsonNode p, String f) {
        try {
            return UUID.fromString(text(p, f));
        } catch (IllegalArgumentException e) {
            throw new InvalidReadingException(f + " is not a UUID");
        }
    }

    private static String text(JsonNode p, String f) {
        JsonNode n = p.get(f);
        if (n == null || n.isNull() || !n.isString()) throw new InvalidReadingException(f + " missing or not a string");
        return n.asString();
    }

    private static BigDecimal number(JsonNode p, String f) {
        JsonNode n = p.get(f);
        if (n == null || n.isNull() || !n.isNumber()) throw new InvalidReadingException(f + " missing or not a number");
        try {
            return n.decimalValue();
        } catch (RuntimeException e) {
            throw new InvalidReadingException(f + " is not a valid number");
        }
    }
}
