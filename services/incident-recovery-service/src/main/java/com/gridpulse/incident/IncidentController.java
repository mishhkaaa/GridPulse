package com.gridpulse.incident;

import com.gridpulse.incident.IncidentModel.*;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(value = "/api/v1/incidents", produces = MediaType.APPLICATION_JSON_VALUE)
public class IncidentController {
    private final IncidentService incidents;

    public IncidentController(IncidentService incidents) {
        this.incidents = incidents;
    }

    @GetMapping
    public IncidentPage list(@RequestParam(defaultValue = "0") @Min(0) int page, @RequestParam(defaultValue = "20") @Min(1) @Max(200) int size,
                             @RequestParam(required = false) IncidentStatus status, @RequestParam(required = false) IncidentType type,
                             @RequestParam(required = false) String subjectId) {
        return incidents.list(page, size, status, type, subjectId);
    }

    @GetMapping("/{incidentId}")
    public Incident get(@PathVariable UUID incidentId) {
        return incidents.get(incidentId);
    }

    @PostMapping("/{incidentId}/resolve")
    public Incident resolve(@PathVariable UUID incidentId) {
        return incidents.resolveById(incidentId, Resolution.MANUAL);
    }
}
