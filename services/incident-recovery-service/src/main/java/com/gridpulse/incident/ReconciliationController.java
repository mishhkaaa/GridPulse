package com.gridpulse.incident;

import com.gridpulse.incident.ReconciliationService.Run;
import com.gridpulse.incident.ReconciliationService.RunPage;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(value = "/api/v1/reconciliation/runs", produces = MediaType.APPLICATION_JSON_VALUE)
public class ReconciliationController {
    public record StartRequest(Boolean dryRun) {}

    private final ReconciliationService service;

    public ReconciliationController(ReconciliationService service) {
        this.service = service;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Run start(@RequestBody(required = false) StartRequest body) {
        return service.start(body != null && Boolean.TRUE.equals(body.dryRun()));
    }

    @GetMapping
    public RunPage list(@RequestParam(defaultValue = "0") @Min(0) int page, @RequestParam(defaultValue = "20") @Min(1) @Max(200) int size) {
        return service.list(page, size);
    }

    @GetMapping("/{runId}")
    public Run get(@PathVariable UUID runId) {
        return service.get(runId);
    }
}
