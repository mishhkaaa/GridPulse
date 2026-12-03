package com.gridpulse.session.api;

import com.gridpulse.session.dto.*;
import com.gridpulse.session.service.SessionService;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/sessions")
public class SessionController {

    private final SessionService service;

    public SessionController(SessionService service) {
        this.service = service;
    }

    @PostMapping
    public ResponseEntity<SessionDto> createSession(
            @RequestHeader("Idempotency-Key") UUID idempotencyKey,
            @Valid @RequestBody SessionCreateRequest req) {
        var session = service.createSession(req, idempotencyKey);
        var location = ServletUriComponentsBuilder.fromCurrentRequest()
                .path("/{id}").buildAndExpand(session.getSessionId()).toUri();
        // Contract: POST /sessions answers 202 Accepted (durably stored; allocation is asynchronous) with a Location header.
        return ResponseEntity.accepted().location(location).body(SessionDto.from(session));
    }

    @GetMapping
    public ResponseEntity<PageResponse<SessionDto>> listSessions(
            @RequestParam(required = false) String status,
            @RequestParam(required = false) UUID vehicleId,
            @RequestParam(required = false) UUID stationId,
            @RequestParam(required = false) Boolean activeOnly,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        var result = service.listSessions(status, vehicleId, stationId, activeOnly, page, size);
        return ResponseEntity.ok(PageResponse.from(result.map(SessionDto::from)));
    }

    @GetMapping("/{sessionId}")
    public ResponseEntity<SessionDto> getSession(@PathVariable UUID sessionId) {
        return ResponseEntity.ok(SessionDto.from(service.getSession(sessionId)));
    }

    @GetMapping("/{sessionId}/transitions")
    public ResponseEntity<Map<String, Object>> getTransitions(@PathVariable UUID sessionId) {
        var items = service.getTransitions(sessionId).stream().map(TransitionDto::from).toList();
        return ResponseEntity.ok(Map.of("items", items));
    }

    @PostMapping("/{sessionId}/cancel")
    public ResponseEntity<SessionDto> cancel(
            @PathVariable UUID sessionId,
            @RequestBody(required = false) Map<String, String> body) {
        var reason = body != null ? body.getOrDefault("reason", "USER_CANCELLED") : "USER_CANCELLED";
        return ResponseEntity.ok(SessionDto.from(service.cancelSession(sessionId, reason)));
    }

    @PostMapping("/{sessionId}/pause")
    public ResponseEntity<SessionDto> pause(@PathVariable UUID sessionId) {
        return ResponseEntity.ok(SessionDto.from(service.pauseSession(sessionId)));
    }

    @PostMapping("/{sessionId}/resume")
    public ResponseEntity<SessionDto> resume(@PathVariable UUID sessionId) {
        return ResponseEntity.ok(SessionDto.from(service.resumeSession(sessionId)));
    }
}
