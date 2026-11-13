package com.gridpulse.vehicle;

import com.gridpulse.vehicle.VehicleModel.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.net.URI;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/vehicles")
public class VehicleController {
    private final VehicleService service;

    public VehicleController(VehicleService service) {
        this.service = service;
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> register(@RequestHeader("Idempotency-Key") UUID idempotencyKey, @Valid @RequestBody VehicleCreate body) {
        VehicleService.CreateResult r = service.register(idempotencyKey, body);
        ResponseEntity.BodyBuilder b = ResponseEntity.status(r.status()).contentType(MediaType.APPLICATION_JSON);
        if (r.replay()) b.header("Idempotent-Replay", "true");
        else b.location(URI.create("/api/v1/vehicles/" + r.vehicleId()));
        return b.body(r.bodyJson());
    }

    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public VehiclePage list(@RequestParam(defaultValue = "0") @Min(0) int page,
                            @RequestParam(defaultValue = "20") @Min(1) @Max(200) int size,
                            @RequestParam(required = false) PriorityClass priorityClass) {
        return service.list(page, size, priorityClass);
    }

    @GetMapping(value = "/{vehicleId}", produces = MediaType.APPLICATION_JSON_VALUE)
    public Vehicle get(@PathVariable UUID vehicleId) {
        return service.get(vehicleId);
    }

    @PutMapping(value = "/{vehicleId}", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public Vehicle update(@PathVariable UUID vehicleId, @Valid @RequestBody VehicleUpdate body) {
        return service.update(vehicleId, body);
    }
}
