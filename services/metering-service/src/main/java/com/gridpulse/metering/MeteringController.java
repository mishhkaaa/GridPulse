package com.gridpulse.metering;

import com.gridpulse.metering.MeteringQueryService.*;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.time.Instant;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(value = "/api/v1/metering", produces = MediaType.APPLICATION_JSON_VALUE)
public class MeteringController {
    private final MeteringQueryService queries;

    public MeteringController(MeteringQueryService queries) {
        this.queries = queries;
    }

    @GetMapping("/readings")
    public ReadingPage readings(@RequestParam UUID sessionId, @RequestParam(required = false) Instant from, @RequestParam(required = false) Instant to,
                                @RequestParam(defaultValue = "0") @Min(0) int page, @RequestParam(defaultValue = "20") @Min(1) @Max(200) int size) {
        return queries.readings(sessionId, from, to, page, size);
    }

    @GetMapping("/sessions/{sessionId}/summary")
    public SessionMeterSummary summary(@PathVariable UUID sessionId) {
        return queries.summary(sessionId);
    }

    @GetMapping("/feeders/{feederId}/load")
    public FeederLoad load(@PathVariable UUID feederId) {
        return queries.feederLoad(feederId);
    }
}
