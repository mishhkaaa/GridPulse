package com.gridpulse.vehicle;

import com.gridpulse.platform.messaging.EventCodec;
import com.gridpulse.platform.messaging.OutboxWriter;
import com.gridpulse.platform.web.ApiException;
import com.gridpulse.platform.web.ErrorCode;
import com.gridpulse.platform.web.IdempotencyStore;
import com.gridpulse.vehicle.VehicleModel.*;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Service
public class VehicleService {
    public static final String TOPIC = "gridpulse.vehicle.events.v1";
    static final String PRODUCER = "Vehicle Service";

    private final JdbcClient jdbc;
    private final OutboxWriter outbox;
    private final EventCodec codec;
    private final IdempotencyStore idempotency;
    private final ObjectMapper mapper;
    private final Counter registered;

    public VehicleService(JdbcClient jdbc, OutboxWriter outbox, EventCodec codec, IdempotencyStore idempotency,
                          ObjectMapper mapper, MeterRegistry registry) {
        this.jdbc = jdbc;
        this.outbox = outbox;
        this.codec = codec;
        this.idempotency = idempotency;
        this.mapper = mapper;
        this.registered = Counter.builder("gridpulse_vehicles_registered_total").register(registry);
        Gauge.builder("gridpulse_vehicles_total", this, v -> v.count()).register(registry);
    }

    /** Result of a create: the response JSON is stored for idempotent replay. */
    public record CreateResult(int status, String bodyJson, boolean replay, UUID vehicleId) {}

    @Transactional
    public CreateResult register(UUID idempotencyKey, VehicleCreate request) {
        VehicleCreate v = request.normalized();
        String hash = IdempotencyStore.hash(mapper.writeValueAsString(v));
        Optional<IdempotencyStore.Stored> replay = idempotency.begin(idempotencyKey, "POST /api/v1/vehicles", hash);
        if (replay.isPresent()) {
            return new CreateResult(200, replay.get().body(), true, null);
        }
        UUID id = UUID.randomUUID();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        jdbc.sql("""
                INSERT INTO vehicles(vehicle_id, registration_number, battery_capacity_kwh, max_charge_power_kw, connector_type,
                                     priority_class, version, created_at, updated_at)
                VALUES (:id, :reg, :bat, :pow, :conn, :prio, 0, :now, :now)
                """)
                .param("id", id).param("reg", v.registrationNumber()).param("bat", v.batteryCapacityKwh()).param("pow", v.maxChargePowerKw())
                .param("conn", v.connectorType().name()).param("prio", v.priorityClass().name()).param("now", Timestamp.from(now)).update();
        outbox.write(TOPIC, id.toString(), codec.create("vehicle.registered", PRODUCER, "Vehicle", id, null,
                new VehicleRegisteredPayload(id, v.registrationNumber(), v.batteryCapacityKwh(), v.maxChargePowerKw(), v.connectorType(), v.priorityClass())));
        Vehicle created = get(id);
        String body = mapper.writeValueAsString(created);
        idempotency.complete(idempotencyKey, 201, body);
        registered.increment();
        return new CreateResult(201, body, false, id);
    }

    @Transactional
    public Vehicle update(UUID id, VehicleUpdate request) {
        VehicleCreate v = request.asCreate();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        int n = jdbc.sql("""
                UPDATE vehicles SET registration_number = :reg, battery_capacity_kwh = :bat, max_charge_power_kw = :pow,
                       connector_type = :conn, priority_class = :prio, version = version + 1, updated_at = :now
                WHERE vehicle_id = :id AND version = :ver
                """)
                .param("reg", v.registrationNumber()).param("bat", v.batteryCapacityKwh()).param("pow", v.maxChargePowerKw())
                .param("conn", v.connectorType().name()).param("prio", v.priorityClass().name()).param("now", Timestamp.from(now))
                .param("id", id).param("ver", request.version()).update();
        if (n == 0) {
            get(id); // 404 if it does not exist
            throw new ApiException(ErrorCode.CONFLICT, "stale version " + request.version() + ": the vehicle was changed by someone else");
        }
        Vehicle updated = get(id);
        outbox.write(TOPIC, id.toString(), codec.create("vehicle.updated", PRODUCER, "Vehicle", id, null,
                new VehicleUpdatedPayload(id, updated.version(), updated.registrationNumber(), updated.batteryCapacityKwh(),
                        updated.maxChargePowerKw(), updated.connectorType(), updated.priorityClass())));
        return updated;
    }

    @Transactional(readOnly = true)
    public Vehicle get(UUID id) {
        return jdbc.sql("SELECT * FROM vehicles WHERE vehicle_id = :id").param("id", id)
                .query(VehicleService::map).optional().orElseThrow(() -> ApiException.notFound("vehicle", id));
    }

    @Transactional(readOnly = true)
    public VehiclePage list(int page, int size, PriorityClass priority) {
        String where = priority == null ? "" : " WHERE priority_class = :prio";
        var countQ = jdbc.sql("SELECT count(*) FROM vehicles" + where);
        var listQ = jdbc.sql("SELECT * FROM vehicles" + where + " ORDER BY created_at, vehicle_id LIMIT :size OFFSET :off");
        if (priority != null) {
            countQ = countQ.param("prio", priority.name());
            listQ = listQ.param("prio", priority.name());
        }
        long total = countQ.query(Long.class).single();
        var items = listQ.param("size", size).param("off", (long) page * size).query(VehicleService::map).list();
        return new VehiclePage(items, page, size, total, (int) Math.ceil(total / (double) size));
    }

    private long count() {
        try {
            return jdbc.sql("SELECT count(*) FROM vehicles").query(Long.class).single();
        } catch (Exception e) {
            return -1;
        }
    }

    private static Vehicle map(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        return new Vehicle(rs.getObject("vehicle_id", UUID.class), rs.getString("registration_number"), rs.getBigDecimal("battery_capacity_kwh"),
                rs.getBigDecimal("max_charge_power_kw"), ConnectorType.valueOf(rs.getString("connector_type")),
                PriorityClass.valueOf(rs.getString("priority_class")), rs.getLong("version"), rs.getTimestamp("created_at").toInstant());
    }
}
