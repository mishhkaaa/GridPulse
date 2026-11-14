package com.gridpulse.station;

import com.gridpulse.platform.messaging.EventCodec;
import com.gridpulse.platform.messaging.OutboxWriter;
import com.gridpulse.platform.web.ApiException;
import com.gridpulse.platform.web.ErrorCode;
import com.gridpulse.platform.web.IdempotencyStore;
import com.gridpulse.station.StationModel.*;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

/** Station and charger registry plus operational state transitions. Every state change and its event commit atomically (outbox). */
@Service
public class StationService {
    private static final Logger log = LoggerFactory.getLogger(StationService.class);
    public static final String TOPIC = "gridpulse.station.events.v1";
    static final String PRODUCER = "Station Service";

    /** Derived charger status, evaluated in SQL so it can never drift from the facts it is derived from. */
    static final String DERIVED_STATUS = """
            CASE WHEN c.faulted THEN 'FAULTED' WHEN s.status = 'OFFLINE' THEN 'OFFLINE'
                 WHEN k.claim_id IS NOT NULL THEN 'OCCUPIED' ELSE 'AVAILABLE' END""";
    static final String CHARGER_JOIN = """
            FROM chargers c JOIN stations s ON s.station_id = c.station_id
            LEFT JOIN charger_claims k ON k.charger_id = c.charger_id AND k.status IN ('HELD','CONFIRMED')""";

    private final JdbcClient jdbc;
    private final OutboxWriter outbox;
    private final EventCodec codec;
    private final IdempotencyStore idempotency;
    private final ObjectMapper mapper;
    private final Counter registered;
    private final Counter wentOffline;
    private final Counter wentOnline;

    public StationService(JdbcClient jdbc, OutboxWriter outbox, EventCodec codec, IdempotencyStore idempotency, ObjectMapper mapper,
                          MeterRegistry registry) {
        this.jdbc = jdbc;
        this.outbox = outbox;
        this.codec = codec;
        this.idempotency = idempotency;
        this.mapper = mapper;
        this.registered = Counter.builder("gridpulse_stations_registered_total").register(registry);
        this.wentOffline = Counter.builder("gridpulse_station_offline_total").register(registry);
        this.wentOnline = Counter.builder("gridpulse_station_online_total").register(registry);
        for (StationStatus st : StationStatus.values()) {
            Gauge.builder("gridpulse_stations", this, s -> s.countStations(st)).tag("status", st.name()).register(registry);
        }
        for (ChargerStatus st : ChargerStatus.values()) {
            Gauge.builder("gridpulse_chargers", this, s -> s.countChargers(st)).tag("status", st.name()).register(registry);
        }
        Gauge.builder("gridpulse_station_availability_ratio", this, StationService::availabilityRatio).register(registry);
    }

    public record CreateResult(int status, String bodyJson, boolean replay, UUID stationId) {}

    // ---------------------------------------------------------------- registry

    @Transactional
    public CreateResult register(UUID idempotencyKey, StationCreate request) {
        String hash = IdempotencyStore.hash(mapper.writeValueAsString(request));
        Optional<IdempotencyStore.Stored> replay = idempotency.begin(idempotencyKey, "POST /api/v1/stations", hash);
        if (replay.isPresent()) return new CreateResult(200, replay.get().body(), true, null);

        UUID stationId = UUID.randomUUID();
        Instant now = now();
        jdbc.sql("""
                INSERT INTO stations(station_id, name, feeder_id, status, version, created_at, updated_at)
                VALUES (:id, :name, :feeder, 'ONLINE', 0, :now, :now)
                """).param("id", stationId).param("name", request.name().trim()).param("feeder", request.feederId()).param("now", Timestamp.from(now)).update();
        List<ChargerRef> refs = new ArrayList<>();
        for (ChargerCreate c : request.chargers()) {
            UUID chargerId = UUID.randomUUID();
            jdbc.sql("INSERT INTO chargers(charger_id, station_id, max_power_kw, connector_type, version) VALUES (:id, :st, :p, :t, 0)")
                    .param("id", chargerId).param("st", stationId).param("p", c.maxPowerKw().setScale(3, java.math.RoundingMode.HALF_UP))
                    .param("t", c.connectorType().name()).update();
            refs.add(new ChargerRef(chargerId, c.maxPowerKw().setScale(3, java.math.RoundingMode.HALF_UP), c.connectorType()));
        }
        outbox.write(TOPIC, stationId.toString(), codec.create("station.registered", PRODUCER, "Station", stationId, null,
                new StationRegisteredPayload(stationId, request.name().trim(), request.feederId(), refs)));
        String body = mapper.writeValueAsString(get(stationId));
        idempotency.complete(idempotencyKey, 201, body);
        registered.increment();
        return new CreateResult(201, body, false, stationId);
    }

    @Transactional(readOnly = true)
    public Station get(UUID id) {
        var row = jdbc.sql("SELECT * FROM stations WHERE station_id = :id").param("id", id).query(StationService::mapStationRow).optional()
                .orElseThrow(() -> ApiException.notFound("station", id));
        return withChargers(List.of(row)).getFirst();
    }

    @Transactional(readOnly = true)
    public StationPage list(int page, int size, StationStatus status, UUID feederId) {
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        if (status != null) where.append(" AND status = :status");
        if (feederId != null) where.append(" AND feeder_id = :feeder");
        var count = jdbc.sql("SELECT count(*) FROM stations" + where);
        var q = jdbc.sql("SELECT * FROM stations" + where + " ORDER BY created_at, station_id LIMIT :size OFFSET :off");
        if (status != null) { count = count.param("status", status.name()); q = q.param("status", status.name()); }
        if (feederId != null) { count = count.param("feeder", feederId); q = q.param("feeder", feederId); }
        long total = count.query(Long.class).single();
        var rows = q.param("size", size).param("off", (long) page * size).query(StationService::mapStationRow).list();
        return new StationPage(withChargers(rows), page, size, total, (int) Math.ceil(total / (double) size));
    }

    @Transactional(readOnly = true)
    public Charger getCharger(UUID chargerId) {
        return jdbc.sql("SELECT c.*, " + DERIVED_STATUS + " AS derived_status " + CHARGER_JOIN + " WHERE c.charger_id = :id")
                .param("id", chargerId).query(StationService::mapCharger).optional().orElseThrow(() -> ApiException.notFound("charger", chargerId));
    }

    private List<Station> withChargers(List<Station> stations) {
        if (stations.isEmpty()) return stations;
        List<UUID> ids = stations.stream().map(Station::stationId).toList();
        Map<UUID, List<Charger>> byStation = jdbc.sql("SELECT c.*, " + DERIVED_STATUS + " AS derived_status " + CHARGER_JOIN
                        + " WHERE c.station_id IN (:ids) ORDER BY c.charger_id")
                .param("ids", ids).query(StationService::mapCharger).list().stream().collect(Collectors.groupingBy(Charger::stationId));
        return stations.stream().map(s -> new Station(s.stationId(), s.name(), s.feederId(), s.status(), byStation.getOrDefault(s.stationId(), List.of()), s.createdAt())).toList();
    }

    // ---------------------------------------------------------------- station state transitions (idempotent)

    /** ONLINE -> OFFLINE. Already offline: no event; a MANUAL request upgrades the reason so heartbeats cannot revive it. */
    @Transactional
    public Station setOffline(UUID stationId, OfflineReason reason, UUID causationId) {
        var row = jdbc.sql("SELECT station_id, feeder_id, status, offline_reason FROM stations WHERE station_id = :id FOR UPDATE").param("id", stationId)
                .query((rs, i) -> new String[]{rs.getString("feeder_id"), rs.getString("status"), rs.getString("offline_reason")}).optional()
                .orElseThrow(() -> ApiException.notFound("station", stationId));
        if (row[1].equals("OFFLINE")) {
            if (reason == OfflineReason.MANUAL && !"MANUAL".equals(row[2])) {
                jdbc.sql("UPDATE stations SET offline_reason = 'MANUAL', version = version + 1, updated_at = now() WHERE station_id = :id").param("id", stationId).update();
            }
            return get(stationId);
        }
        Instant now = now();
        jdbc.sql("UPDATE stations SET status = 'OFFLINE', offline_reason = :r, version = version + 1, updated_at = :now WHERE station_id = :id")
                .param("r", reason.name()).param("now", Timestamp.from(now)).param("id", stationId).update();
        List<UUID> chargers = jdbc.sql("SELECT charger_id FROM chargers WHERE station_id = :id ORDER BY charger_id").param("id", stationId).query(UUID.class).list();
        outbox.write(TOPIC, stationId.toString(), codec.create("station.offline", PRODUCER, "Station", stationId, causationId,
                new StationOfflinePayload(stationId, UUID.fromString(row[0]), reason, now, chargers)));
        wentOffline.increment();
        log.info("station {} OFFLINE ({})", stationId, reason);
        return get(stationId);
    }

    /** OFFLINE -> ONLINE. With {@code respectManual}, a station taken offline by an operator stays offline (used by heartbeats). */
    @Transactional
    public Station setOnline(UUID stationId, UUID causationId, boolean respectManual) {
        String sql = "UPDATE stations SET status = 'ONLINE', offline_reason = NULL, version = version + 1, updated_at = :now "
                + "WHERE station_id = :id AND status = 'OFFLINE'" + (respectManual ? " AND offline_reason IS DISTINCT FROM 'MANUAL'" : "") + " RETURNING feeder_id";
        Instant now = now();
        Optional<UUID> feeder = jdbc.sql(sql).param("now", Timestamp.from(now)).param("id", stationId).query(UUID.class).optional();
        if (feeder.isPresent()) {
            outbox.write(TOPIC, stationId.toString(), codec.create("station.online", PRODUCER, "Station", stationId, causationId,
                    new StationOnlinePayload(stationId, feeder.get(), now)));
            wentOnline.increment();
            log.info("station {} ONLINE", stationId);
        } else {
            requireStation(stationId);
        }
        return get(stationId);
    }

    @Transactional(readOnly = true)
    public List<UUID> onlineStationIds() {
        return jdbc.sql("SELECT station_id FROM stations WHERE status = 'ONLINE'").query(UUID.class).list();
    }

    @Transactional(readOnly = true)
    public void requireStation(UUID id) {
        Boolean exists = jdbc.sql("SELECT EXISTS(SELECT 1 FROM stations WHERE station_id = :id)").param("id", id).query(Boolean.class).single();
        if (!Boolean.TRUE.equals(exists)) throw ApiException.notFound("station", id);
    }

    // ---------------------------------------------------------------- charger faults (idempotent)

    @Transactional(noRollbackFor = ApiException.class)
    public Charger faultCharger(UUID chargerId, FaultReason reason, UUID causationId) {
        var row = jdbc.sql("SELECT station_id, faulted FROM chargers WHERE charger_id = :id FOR UPDATE").param("id", chargerId)
                .query((rs, i) -> new Object[]{rs.getObject("station_id", UUID.class), rs.getBoolean("faulted")}).optional()
                .orElseThrow(() -> ApiException.notFound("charger", chargerId));
        if (!(Boolean) row[1]) {
            jdbc.sql("UPDATE chargers SET faulted = true, fault_reason = :r, version = version + 1 WHERE charger_id = :id").param("r", reason.name()).param("id", chargerId).update();
            UUID stationId = (UUID) row[0];
            outbox.write(TOPIC, stationId.toString(), codec.create("charger.faulted", PRODUCER, "Charger", chargerId, causationId,
                    new ChargerFaultedPayload(chargerId, stationId, reason, now())));
            log.info("charger {} FAULTED ({})", chargerId, reason);
        }
        return getCharger(chargerId);
    }

    /** @param onlyIfReason if non-null the charger is recovered only when it was faulted for exactly this reason (used by incident-driven recovery). */
    @Transactional(noRollbackFor = ApiException.class)
    public Charger recoverCharger(UUID chargerId, FaultReason onlyIfReason, UUID causationId) {
        var row = jdbc.sql("SELECT station_id, faulted, fault_reason FROM chargers WHERE charger_id = :id FOR UPDATE").param("id", chargerId)
                .query((rs, i) -> new Object[]{rs.getObject("station_id", UUID.class), rs.getBoolean("faulted"), rs.getString("fault_reason")}).optional()
                .orElseThrow(() -> ApiException.notFound("charger", chargerId));
        boolean eligible = (Boolean) row[1] && (onlyIfReason == null || onlyIfReason.name().equals(row[2]));
        if (eligible) {
            jdbc.sql("UPDATE chargers SET faulted = false, fault_reason = NULL, version = version + 1 WHERE charger_id = :id").param("id", chargerId).update();
            UUID stationId = (UUID) row[0];
            outbox.write(TOPIC, stationId.toString(), codec.create("charger.recovered", PRODUCER, "Charger", chargerId, causationId,
                    new ChargerRecoveredPayload(chargerId, stationId, now())));
            log.info("charger {} recovered", chargerId);
        }
        return getCharger(chargerId);
    }

    // ---------------------------------------------------------------- metrics helpers

    private double countStations(StationStatus st) {
        try { return jdbc.sql("SELECT count(*) FROM stations WHERE status = :s").param("s", st.name()).query(Long.class).single(); }
        catch (Exception e) { return Double.NaN; }
    }

    private double countChargers(ChargerStatus st) {
        try { return jdbc.sql("SELECT count(*) FROM (SELECT " + DERIVED_STATUS + " AS st " + CHARGER_JOIN + ") x WHERE st = :s").param("s", st.name()).query(Long.class).single(); }
        catch (Exception e) { return Double.NaN; }
    }

    private double availabilityRatio() {
        try {
            double total = jdbc.sql("SELECT count(*) FROM chargers").query(Long.class).single();
            return total == 0 ? 1.0 : countChargers(ChargerStatus.AVAILABLE) / total;
        } catch (Exception e) { return Double.NaN; }
    }

    private static Instant now() { return Instant.now().truncatedTo(ChronoUnit.MILLIS); }

    private static Station mapStationRow(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        return new Station(rs.getObject("station_id", UUID.class), rs.getString("name"), rs.getObject("feeder_id", UUID.class),
                StationStatus.valueOf(rs.getString("status")), List.of(), rs.getTimestamp("created_at").toInstant());
    }

    private static Charger mapCharger(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        return new Charger(rs.getObject("charger_id", UUID.class), rs.getObject("station_id", UUID.class), rs.getBigDecimal("max_power_kw"),
                ConnectorType.valueOf(rs.getString("connector_type")), ChargerStatus.valueOf(rs.getString("derived_status")));
    }
}
