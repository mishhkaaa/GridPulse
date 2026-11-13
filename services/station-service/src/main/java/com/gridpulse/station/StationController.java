package com.gridpulse.station;

import com.gridpulse.station.StationModel.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.net.URI;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
public class StationController {
    private final StationService stations;
    private final ClaimService claims;
    private final LivenessService liveness;

    public StationController(StationService stations, ClaimService claims, LivenessService liveness) {
        this.stations = stations;
        this.claims = claims;
        this.liveness = liveness;
    }

    // ------------------------------------------------------------ stations
    @PostMapping(value = "/stations", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> register(@RequestHeader("Idempotency-Key") UUID key, @Valid @RequestBody StationCreate body) {
        StationService.CreateResult r = stations.register(key, body);
        ResponseEntity.BodyBuilder b = ResponseEntity.status(r.status()).contentType(MediaType.APPLICATION_JSON);
        if (r.replay()) b.header("Idempotent-Replay", "true");
        else {
            liveness.touch(r.stationId()); // a freshly registered station starts with a full heartbeat grace window
            b.location(URI.create("/api/v1/stations/" + r.stationId()));
        }
        return b.body(r.bodyJson());
    }

    @GetMapping(value = "/stations", produces = MediaType.APPLICATION_JSON_VALUE)
    public StationPage list(@RequestParam(defaultValue = "0") @Min(0) int page, @RequestParam(defaultValue = "20") @Min(1) @Max(200) int size,
                            @RequestParam(required = false) StationStatus status, @RequestParam(required = false) UUID feederId) {
        return stations.list(page, size, status, feederId);
    }

    @GetMapping(value = "/stations/{stationId}", produces = MediaType.APPLICATION_JSON_VALUE)
    public Station get(@PathVariable UUID stationId) {
        return stations.get(stationId);
    }

    @PostMapping("/stations/{stationId}/heartbeat")
    @org.springframework.web.bind.annotation.ResponseStatus(HttpStatus.NO_CONTENT)
    public void heartbeat(@PathVariable UUID stationId) {
        stations.requireStation(stationId);
        liveness.touch(stationId);
        stations.setOnline(stationId, null, true); // revives HEARTBEAT_TIMEOUT/FAULT outages, never an operator's MANUAL offline
    }

    @PostMapping(value = "/stations/{stationId}/offline", produces = MediaType.APPLICATION_JSON_VALUE)
    public Station offline(@PathVariable UUID stationId) {
        return stations.setOffline(stationId, OfflineReason.MANUAL, null);
    }

    @PostMapping(value = "/stations/{stationId}/online", produces = MediaType.APPLICATION_JSON_VALUE)
    public Station online(@PathVariable UUID stationId) {
        liveness.touch(stationId);
        return stations.setOnline(stationId, null, false);
    }

    // ------------------------------------------------------------ chargers
    @GetMapping(value = "/chargers/{chargerId}", produces = MediaType.APPLICATION_JSON_VALUE)
    public Charger charger(@PathVariable UUID chargerId) {
        return stations.getCharger(chargerId);
    }

    @PostMapping(value = "/chargers/{chargerId}/fault", produces = MediaType.APPLICATION_JSON_VALUE)
    public Charger fault(@PathVariable UUID chargerId, @RequestBody(required = false) FaultRequest body) {
        FaultReason reason = body == null || body.reason() == null ? FaultReason.HARDWARE_FAULT : body.reason();
        return stations.faultCharger(chargerId, reason, null);
    }

    @PostMapping(value = "/chargers/{chargerId}/recover", produces = MediaType.APPLICATION_JSON_VALUE)
    public Charger recover(@PathVariable UUID chargerId) {
        return stations.recoverCharger(chargerId, null, null);
    }

    // ------------------------------------------------------------ claims
    @PostMapping(value = "/chargers/{chargerId}/claims", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Claim> claim(@PathVariable UUID chargerId, @Valid @RequestBody ClaimCreate body) {
        ClaimService.ClaimResult r = claims.claim(chargerId, body.sessionId(), body.ttlSec());
        return ResponseEntity.status(r.created() ? HttpStatus.CREATED : HttpStatus.OK).body(r.claim());
    }

    @DeleteMapping("/chargers/{chargerId}/claims/{sessionId}")
    @org.springframework.web.bind.annotation.ResponseStatus(HttpStatus.NO_CONTENT)
    public void release(@PathVariable UUID chargerId, @PathVariable UUID sessionId) {
        claims.release(chargerId, sessionId);
    }

    @GetMapping(value = "/claims", produces = MediaType.APPLICATION_JSON_VALUE)
    public ClaimPage claims(@RequestParam(defaultValue = "0") @Min(0) int page, @RequestParam(defaultValue = "20") @Min(1) @Max(200) int size,
                            @RequestParam(required = false) ClaimStatus status, @RequestParam(required = false) UUID sessionId) {
        return claims.list(page, size, status, sessionId);
    }
}
