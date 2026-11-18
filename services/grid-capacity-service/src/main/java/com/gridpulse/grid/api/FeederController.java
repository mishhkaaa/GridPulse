package com.gridpulse.grid.api;

import com.gridpulse.grid.dto.*;
import com.gridpulse.grid.service.GridCapacityService;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

import java.util.UUID;

@RestController
@RequestMapping("/api/v1/feeders")
public class FeederController {

    private final GridCapacityService service;

    public FeederController(GridCapacityService service) {
        this.service = service;
    }

    @PostMapping
    public ResponseEntity<FeederDto> createFeeder(
            @RequestHeader(value = "Idempotency-Key") UUID idempotencyKey,
            @Valid @RequestBody FeederCreateRequest req) {
        var feeder = service.createFeeder(req, idempotencyKey);
        var location = ServletUriComponentsBuilder.fromCurrentRequest()
                .path("/{id}").buildAndExpand(feeder.feederId()).toUri();
        return ResponseEntity.created(location).body(feeder);
    }

    @GetMapping
    public ResponseEntity<PageResponse<FeederDto>> listFeeders(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        return ResponseEntity.ok(PageResponse.from(service.listFeeders(page, size)));
    }

    @GetMapping("/{feederId}")
    public ResponseEntity<FeederDto> getFeeder(@PathVariable UUID feederId) {
        return ResponseEntity.ok(service.getFeeder(feederId));
    }

    @PutMapping("/{feederId}/capacity")
    public ResponseEntity<CapacityChangeResultDto> setCapacity(
            @PathVariable UUID feederId,
            @Valid @RequestBody CapacityChangeRequest req) {
        return ResponseEntity.ok(service.setFeederCapacity(feederId, req));
    }

    @GetMapping("/{feederId}/audit")
    public ResponseEntity<FeederAuditDto> auditFeeder(@PathVariable UUID feederId) {
        return ResponseEntity.ok(service.auditFeeder(feederId));
    }
}
