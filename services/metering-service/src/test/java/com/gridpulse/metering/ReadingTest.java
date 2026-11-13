package com.gridpulse.metering;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.gridpulse.platform.messaging.EventEnvelope;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/** Pure-logic tests: reading validation and batch aggregation. No containers. */
class ReadingTest {
    static final ObjectMapper M = JsonMapper.builder().build();
    static final Instant NOW = Instant.parse("2026-11-13T12:00:00Z");
    static final UUID S = UUID.randomUUID(), C = UUID.randomUUID();

    static EventEnvelope env(Map<String, Object> overrides) {
        var p = M.createObjectNode();
        p.put("sessionId", S.toString()).put("chargerId", C.toString()).put("seq", 5).put("measuredAt", "2026-11-13T11:59:00Z")
                .put("powerKw", 7.2).put("cumulativeEnergyKwh", 3.4).put("socPercent", 26.5);
        overrides.forEach((k, v) -> {
            if (v == null) p.putNull(k); else p.set(k, M.valueToTree(v));
        });
        return new EventEnvelope(UUID.randomUUID(), "meter.reading.recorded", 1, NOW, "dev", "ChargingSession", S, null, null, p);
    }

    static Reading ok(Map<String, Object> o) { return Reading.from(env(o), NOW, 7, 1000); }

    @Test
    void validReadingIsParsedAndScaled() {
        Reading r = ok(Map.of());
        assertThat(r.sessionId()).isEqualTo(S);
        assertThat(r.seq()).isEqualTo(5);
        assertThat(r.powerKw()).isEqualByComparingTo("7.200");
        assertThat(r.cumulativeEnergyKwh().scale()).isEqualTo(4);
        assertThat(r.socPercent().scale()).isEqualTo(2);
    }

    @Test
    void rejectsEveryInvalidFieldWithAnInvalidReadingException() {
        List<Map<String, Object>> bad = List.of(
                Map.of("powerKw", -0.1), Map.of("powerKw", 1000.5), Map.of("cumulativeEnergyKwh", -1), Map.of("socPercent", 100.1), Map.of("socPercent", -1),
                Map.of("seq", -1), Map.of("seq", "five"), Map.of("sessionId", "nope"), Map.of("chargerId", 7), Map.of("measuredAt", "yesterday"),
                Map.of("measuredAt", "2026-11-01T00:00:00Z"), Map.of("measuredAt", "2026-11-20T00:00:00Z"));
        for (Map<String, Object> o : bad) {
            assertThatThrownBy(() -> ok(o)).as(o.toString()).isInstanceOf(Reading.InvalidReadingException.class);
        }
    }

    @Test
    void missingFieldsAndWrongEventTypeAreRejected() {
        JsonNode p = env(Map.of()).payload();
        for (String f : List.of("sessionId", "chargerId", "seq", "measuredAt", "powerKw", "cumulativeEnergyKwh", "socPercent")) {
            var copy = p.deepCopy();
            ((tools.jackson.databind.node.ObjectNode) copy).remove(f);
            EventEnvelope e = new EventEnvelope(UUID.randomUUID(), "meter.reading.recorded", 1, NOW, "dev", "ChargingSession", S, null, null, copy);
            assertThatThrownBy(() -> Reading.from(e, NOW, 7, 1000)).as("missing " + f).isInstanceOf(Reading.InvalidReadingException.class);
        }
        EventEnvelope wrong = new EventEnvelope(UUID.randomUUID(), "charging.started", 1, NOW, "x", "Session", S, null, null, p);
        assertThatThrownBy(() -> Reading.from(wrong, NOW, 7, 1000)).isInstanceOf(Reading.InvalidReadingException.class);
    }

    @Test
    void boundaryValuesAreAccepted() {
        ok(Map.of("powerKw", 0, "socPercent", 0, "cumulativeEnergyKwh", 0, "seq", 0));
        ok(Map.of("powerKw", 1000, "socPercent", 100));
        ok(Map.of("measuredAt", "2026-11-06T12:00:00Z"));
    }

    @Test
    void aggregationTakesHighestSeqAsLatestAndMaxCumulativeIndependentOfArrivalOrder() {
        Reading r3 = ok(Map.of("seq", 3, "powerKw", 3.0, "cumulativeEnergyKwh", 3.0));
        Reading r1 = ok(Map.of("seq", 1, "powerKw", 1.0, "cumulativeEnergyKwh", 1.0));
        Reading r2 = ok(Map.of("seq", 2, "powerKw", 2.0, "cumulativeEnergyKwh", 2.0));
        for (List<Reading> order : List.of(List.of(r3, r1, r2), List.of(r1, r2, r3), List.of(r2, r3, r1))) {
            var agg = IngestService.aggregate(order).get(S);
            assertThat(agg.latest().seq()).isEqualTo(3);
            assertThat(agg.latest().powerKw()).isEqualByComparingTo(new BigDecimal("3.0"));
            assertThat(agg.maxCumulative()).isEqualByComparingTo("3.0");
        }
    }

    @Test
    void aggregationIsPerSession() {
        UUID other = UUID.randomUUID();
        Reading a = ok(Map.of("seq", 1));
        Reading b = ok(Map.of("sessionId", other.toString(), "seq", 9, "cumulativeEnergyKwh", 9.0));
        var agg = IngestService.aggregate(List.of(a, b));
        assertThat(agg).hasSize(2);
        assertThat(agg.get(other).latest().seq()).isEqualTo(9);
        assertThat(agg.get(S).latest().seq()).isEqualTo(1);
    }

    @Test
    void cumulativeSemanticsMakeRedeliveryHarmless() {
        // Energy is never summed: delivering the same readings twice yields the same maximum.
        Reading r1 = ok(Map.of("seq", 1, "cumulativeEnergyKwh", 0.5));
        Reading r2 = ok(Map.of("seq", 2, "cumulativeEnergyKwh", 1.0));
        var once = IngestService.aggregate(List.of(r1, r2)).get(S).maxCumulative();
        var twice = IngestService.aggregate(List.of(r1, r2, r1, r2)).get(S).maxCumulative();
        assertThat(twice).isEqualByComparingTo(once);
    }
}
