package com.gridpulse.grid.api;

import com.gridpulse.grid.dto.*;
import com.gridpulse.grid.service.GridCapacityService;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

import java.util.UUID;

@RestController
@RequestMapping("/api/v1/reservations")
public class ReservationController {

    private final GridCapacityService service;

    public ReservationController(GridCapacityService service) {
        this.service = service;
    }

    @PostMapping
    public ResponseEntity<ReservationDto> createReservation(
            @Valid @RequestBody ReservationCreateRequest req) {
        var result = service.createReservation(req);
        if (result.created()) {
            var location = ServletUriComponentsBuilder.fromCurrentRequest()
                    .path("/{id}").buildAndExpand(result.reservation().reservationId()).toUri();
            return ResponseEntity.created(location).body(result.reservation());
        }
        // Idempotent replay -> 200
        return ResponseEntity.ok(result.reservation());
    }

    @GetMapping
    public ResponseEntity<PageResponse<ReservationDto>> listReservations(
            @RequestParam(required = false) UUID feederId,
            @RequestParam(required = false) UUID sessionId,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        return ResponseEntity.ok(PageResponse.from(
                service.listReservations(feederId, sessionId, status, page, size)));
    }

    @GetMapping("/{reservationId}")
    public ResponseEntity<ReservationDto> getReservation(@PathVariable UUID reservationId) {
        return ResponseEntity.ok(service.getReservation(reservationId));
    }

    @DeleteMapping("/{reservationId}")
    public ResponseEntity<Void> releaseReservation(
            @PathVariable UUID reservationId,
            @RequestParam String reason) {
        service.releaseReservation(reservationId, reason);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{reservationId}/confirm")
    public ResponseEntity<ReservationDto> confirmReservation(
            @PathVariable UUID reservationId) {
        return ResponseEntity.ok(service.confirmReservation(reservationId));
    }
}
