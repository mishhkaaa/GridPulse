# Event Catalog

> **Authoritative source:** the JSON Schemas in [events/schemas/](events/schemas/) (one per event, validated against [events/examples/](events/examples/) by `scripts/validate-contracts.py`). This page is the human-readable index; if it ever disagrees with a schema file, the schema wins and this page is a bug. Changes follow [contract-change-policy.md](contract-change-policy.md).

## 1. Conventions

| Topic | Rule |
|---|---|
| Topic naming | `gridpulse.<stream>.<kind>.v<major>`; one topic per **aggregate stream** so every event of one aggregate is totally ordered on one partition. Dead-letter topic: `<topic>.dlq`. |
| Event type | `<noun>.<past-tense-verb>` in lower-case dot form (e.g. `charging.started`). Unique across the system; one producer only. |
| Versioning | `schemaVersion` (integer) in the envelope, `.v1` suffix in the schema file name. Additive optional fields = same version. Anything else = new `schemaVersion`, dual-publish period, see policy. The topic `v<major>` suffix changes only for a break that cannot be expressed per event. |
| Serialization | JSON (UTF-8). `additionalProperties:false` in schemas for the *producer's* tests; **consumers must ignore unknown fields** (tolerant reader). |
| Delivery | At-least-once. Consumers are idempotent (see [05-consistency-and-transactions.md](../architecture/05-consistency-and-transactions.md)). No exactly-once claim. |
| Producer config | `acks=all`, `enable.idempotence=true`, `max.in.flight.requests.per.connection<=5`, publishing only from the transactional outbox (except raw telemetry, produced by the simulator). |
| Key | Always the aggregate's partition key listed below; String UUID. |
| Time | UTC ISO-8601 (`...Z`). Power kW, energy kWh, SoC in percent 0-100. |

### Envelope (all events)

| Field | Type | Meaning |
|---|---|---|
| `eventId` | UUID | Unique per event; dedup key (`processed_events`). |
| `eventType` | string | e.g. `charging.started` |
| `schemaVersion` | int | currently `1` |
| `occurredAt` | timestamp | commit time of the state change |
| `producer` | string | owning service name |
| `aggregateType` / `aggregateId` | string / UUID | the aggregate the event belongs to |
| `correlationId` | UUID | constant for a whole business flow (also in HTTP `X-Correlation-Id`) |
| `causationId` | UUID or null | id of the event/request that directly caused this one |
| `payload` | object | event-specific, below |

Kafka record headers (set by the platform starter, not part of the envelope): `traceparent` (W3C), `x-correlation-id`, `x-event-type`, `x-event-id`, `x-replay` (only when replayed from a DLQ).

### Consumer groups
`<consuming-service-name>` (e.g. `allocation-service`). One group per service per topic; a service that needs a second independent pipeline appends `.<purpose>`. Offsets are committed after the DB transaction (manual ack); see [06-resilience-and-recovery.md](../architecture/06-resilience-and-recovery.md).

## 2. Topics

| Topic | Owner (producer) | Key | Partitions (dev) | Retention (dev) | Purpose |
|---|---|---|---|---|---|
| `gridpulse.vehicle.events.v1` | Vehicle Service | vehicleId | 3 | 7d | Vehicle reference data |
| `gridpulse.station.events.v1` | Station Service | stationId (charger events: stationId) | 3 | 7d | Station/charger availability |
| `gridpulse.grid.events.v1` | Grid Capacity Service | feederId | 3 | 7d | Capacity + reservation outcomes, ordered per feeder |
| `gridpulse.allocation.events.v1` | Allocation Service | sessionId | 6 | 7d | Allocation outcomes |
| `gridpulse.session.events.v1` | Charging Session Service | sessionId | 6 | 7d | Session lifecycle, ordered per session |
| `gridpulse.telemetry.raw.v1` | Simulated charger devices (schema owned by Metering) | sessionId | 6 | 24h | High-volume raw meter readings |
| `gridpulse.metering.progress.v1` | Metering Service | sessionId | 6 | 3d | Rolled-up session progress |
| `gridpulse.incident.events.v1` | Incident & Recovery Service | incidentId | 3 | 7d | Incident lifecycle |

Partition counts are dev values (laptop); the topic definitions in [`infrastructure/kafka/topics.tsv`](../../infrastructure/kafka/topics.tsv) are authoritative. Ordering is guaranteed **per key only**; there is no ordering across aggregates or topics, and consumers must not assume it.

## 3. Producer / consumer matrix

| Event | Topic | Producer | Consumers |
|---|---|---|---|
| `vehicle.registered` | `vehicle.events.v1` | Vehicle Service | Allocation Service (builds local vehicle read model) |
| `vehicle.updated` | `vehicle.events.v1` | Vehicle Service | Allocation Service (updates local vehicle read model) |
| `station.registered` | `station.events.v1` | Station Service | Allocation Service (builds station/charger read model) |
| `station.offline` | `station.events.v1` | Station Service | Allocation Service; Charging Session Service (pauses affected sessions); Incident & Recovery Service |
| `station.online` | `station.events.v1` | Station Service | Allocation Service (re-evaluates waiting requests); Charging Session Service (resumes sessions paused by this outage); Incident & Recovery Service (resolves incident) |
| `charger.faulted` | `station.events.v1` | Station Service | Allocation Service; Charging Session Service (pauses session on that charger); Incident & Recovery Service |
| `charger.recovered` | `station.events.v1` | Station Service | Allocation Service; Charging Session Service (resumes the session paused by this fault); Incident & Recovery Service |
| `grid.capacity.changed` | `grid.events.v1` | Grid Capacity Service | Allocation Service (re-evaluates waiting queue); Incident & Recovery Service (opens/resolves CAPACITY_REDUCTION) |
| `grid.reservation.adjusted` | `grid.events.v1` | Grid Capacity Service | Charging Session Service (updates allocated power of the session) |
| `grid.reservation.released` | `grid.events.v1` | Grid Capacity Service | Allocation Service (re-evaluates waiting queue; cleans claim on EXPIRED/REVOKED_CAPACITY); Charging Session Service (acts on EXPIRED/REVOKED_CAPACITY) |
| `allocation.created` | `allocation.events.v1` | Allocation Service | Charging Session Service (RESERVED, then confirms reservation) |
| `allocation.rejected` | `allocation.events.v1` | Allocation Service | Charging Session Service (WAITING if retryable, else FAILED) |
| `charging.requested` | `session.events.v1` | Charging Session Service | Allocation Service |
| `charging.started` | `session.events.v1` | Charging Session Service | Metering Service (session context); Station Service (confirms charger claim); Incident & Recovery Service |
| `charging.paused` | `session.events.v1` | Charging Session Service | Metering Service; Incident & Recovery Service |
| `charging.resumed` | `session.events.v1` | Charging Session Service | Metering Service |
| `charging.completed` | `session.events.v1` | Charging Session Service | Grid Capacity Service (releases reservation); Station Service (releases charger claim); Allocation Service (drops queued request); Metering Service (finalizes session) |
| `charging.failed` | `session.events.v1` | Charging Session Service | Grid Capacity Service (releases reservation); Station Service (releases charger claim); Allocation Service (drops queued request); Metering Service (finalizes session); Incident & Recovery Service (opens SESSION_STUCK/other incidents for non-user causes) |
| `charging.cancelled` | `session.events.v1` | Charging Session Service | Grid Capacity Service (releases reservation); Station Service (releases charger claim); Allocation Service (drops queued request); Metering Service (finalizes session) |
| `meter.reading.recorded` | `telemetry.raw.v1` | Simulated charger device (simulator) | Metering Service |
| `meter.progress.updated` | `metering.progress.v1` | Metering Service | Charging Session Service (completion detection); Incident & Recovery Service (telemetry-gap detection) |
| `incident.created` | `incident.events.v1` | Incident & Recovery Service | Station Service (acts only on type=TELEMETRY_SILENT: marks the charger faulted) |
| `incident.resolved` | `incident.events.v1` | Incident & Recovery Service | Station Service (acts only on type=TELEMETRY_SILENT: marks the charger recovered) |

## 4. Event definitions

### `vehicle.registered`

A vehicle was registered.

| Attribute | Value |
|---|---|
| Topic | `gridpulse.vehicle.events.v1` |
| Producer | Vehicle Service |
| Consumers | Allocation Service (builds local vehicle read model) |
| Aggregate | Vehicle (`aggregateId` = vehicleId) |
| Partition key | `vehicleId` |
| Ordering | Total order per `vehicleId`; none across keys. |
| Duplicate handling | Dedup on `eventId`. Effects are also state-guarded (idempotent transitions). |
| Schema | [`vehicle.registered.v1.schema.json`](events/schemas/vehicle.registered.v1.schema.json) |
| Example | [`vehicle.registered.v1.example.json`](events/examples/vehicle.registered.v1.example.json) |

| Payload field | Type | Required |
|---|---|---|
| `vehicleId` | UUID | yes |
| `registrationNumber` | string | yes |
| `batteryCapacityKwh` | number > 0 | yes |
| `maxChargePowerKw` | number > 0 | yes |
| `connectorType` | enum: `CCS2`, `TYPE2`, `CHADEMO` | yes |
| `priorityClass` | enum: `STANDARD`, `PRIORITY`, `EMERGENCY` | yes |

### `vehicle.updated`

Vehicle attributes changed. Full state snapshot; consumers apply it only if `version` is greater than the stored one.

| Attribute | Value |
|---|---|
| Topic | `gridpulse.vehicle.events.v1` |
| Producer | Vehicle Service |
| Consumers | Allocation Service (updates local vehicle read model) |
| Aggregate | Vehicle (`aggregateId` = vehicleId) |
| Partition key | `vehicleId` |
| Ordering | Total order per `vehicleId`; none across keys. |
| Duplicate handling | Dedup on `eventId`. Effects are also state-guarded (idempotent transitions). |
| Schema | [`vehicle.updated.v1.schema.json`](events/schemas/vehicle.updated.v1.schema.json) |
| Example | [`vehicle.updated.v1.example.json`](events/examples/vehicle.updated.v1.example.json) |

| Payload field | Type | Required |
|---|---|---|
| `vehicleId` | UUID | yes |
| `version` | integer >= 0 | yes |
| `registrationNumber` | string | yes |
| `batteryCapacityKwh` | number > 0 | yes |
| `maxChargePowerKw` | number > 0 | yes |
| `connectorType` | enum: `CCS2`, `TYPE2`, `CHADEMO` | yes |
| `priorityClass` | enum: `STANDARD`, `PRIORITY`, `EMERGENCY` | yes |

### `station.registered`

A station and its chargers were registered (full snapshot).

| Attribute | Value |
|---|---|
| Topic | `gridpulse.station.events.v1` |
| Producer | Station Service |
| Consumers | Allocation Service (builds station/charger read model) |
| Aggregate | Station (`aggregateId` = stationId) |
| Partition key | `stationId` |
| Ordering | Total order per `stationId`; none across keys. |
| Duplicate handling | Dedup on `eventId`. Effects are also state-guarded (idempotent transitions). |
| Schema | [`station.registered.v1.schema.json`](events/schemas/station.registered.v1.schema.json) |
| Example | [`station.registered.v1.example.json`](events/examples/station.registered.v1.example.json) |

| Payload field | Type | Required |
|---|---|---|
| `stationId` | UUID | yes |
| `name` | string | yes |
| `feederId` | UUID | yes |
| `chargers` | array of {chargerId, maxPowerKw, connectorType} | yes |

### `station.offline`

Station became unavailable (heartbeat timeout, operator action or fault).

| Attribute | Value |
|---|---|
| Topic | `gridpulse.station.events.v1` |
| Producer | Station Service |
| Consumers | Allocation Service; Charging Session Service (pauses affected sessions); Incident & Recovery Service |
| Aggregate | Station (`aggregateId` = stationId) |
| Partition key | `stationId` |
| Ordering | Total order per `stationId`; none across keys. |
| Duplicate handling | Dedup on `eventId`. Effects are also state-guarded (idempotent transitions). |
| Schema | [`station.offline.v1.schema.json`](events/schemas/station.offline.v1.schema.json) |
| Example | [`station.offline.v1.example.json`](events/examples/station.offline.v1.example.json) |

| Payload field | Type | Required |
|---|---|---|
| `stationId` | UUID | yes |
| `feederId` | UUID | yes |
| `reason` | enum: `HEARTBEAT_TIMEOUT`, `MANUAL`, `FAULT` | yes |
| `detectedAt` | timestamp (UTC) | yes |
| `affectedChargerIds` | array of {chargerId, maxPowerKw, connectorType} | yes |

### `station.online`

Station became available again.

| Attribute | Value |
|---|---|
| Topic | `gridpulse.station.events.v1` |
| Producer | Station Service |
| Consumers | Allocation Service (re-evaluates waiting requests); Charging Session Service (resumes sessions paused by this outage); Incident & Recovery Service (resolves incident) |
| Aggregate | Station (`aggregateId` = stationId) |
| Partition key | `stationId` |
| Ordering | Total order per `stationId`; none across keys. |
| Duplicate handling | Dedup on `eventId`. Effects are also state-guarded (idempotent transitions). |
| Schema | [`station.online.v1.schema.json`](events/schemas/station.online.v1.schema.json) |
| Example | [`station.online.v1.example.json`](events/examples/station.online.v1.example.json) |

| Payload field | Type | Required |
|---|---|---|
| `stationId` | UUID | yes |
| `feederId` | UUID | yes |
| `recoveredAt` | timestamp (UTC) | yes |

### `charger.faulted`

A single charger became unusable. Partition key is the owning stationId so charger and station events stay ordered together.

| Attribute | Value |
|---|---|
| Topic | `gridpulse.station.events.v1` |
| Producer | Station Service |
| Consumers | Allocation Service; Charging Session Service (pauses session on that charger); Incident & Recovery Service |
| Aggregate | Charger (`aggregateId` = chargerId) |
| Partition key | `stationId` |
| Ordering | Total order per `stationId`; none across keys. |
| Duplicate handling | Dedup on `eventId`. Effects are also state-guarded (idempotent transitions). |
| Schema | [`charger.faulted.v1.schema.json`](events/schemas/charger.faulted.v1.schema.json) |
| Example | [`charger.faulted.v1.example.json`](events/examples/charger.faulted.v1.example.json) |

| Payload field | Type | Required |
|---|---|---|
| `chargerId` | UUID | yes |
| `stationId` | UUID | yes |
| `reason` | enum: `HARDWARE_FAULT`, `TELEMETRY_SILENT`, `DISCONNECTED` | yes |
| `detectedAt` | timestamp (UTC) | yes |

### `charger.recovered`

A faulted charger is usable again.

| Attribute | Value |
|---|---|
| Topic | `gridpulse.station.events.v1` |
| Producer | Station Service |
| Consumers | Allocation Service; Charging Session Service (resumes the session paused by this fault); Incident & Recovery Service |
| Aggregate | Charger (`aggregateId` = chargerId) |
| Partition key | `stationId` |
| Ordering | Total order per `stationId`; none across keys. |
| Duplicate handling | Dedup on `eventId`. Effects are also state-guarded (idempotent transitions). |
| Schema | [`charger.recovered.v1.schema.json`](events/schemas/charger.recovered.v1.schema.json) |
| Example | [`charger.recovered.v1.example.json`](events/examples/charger.recovered.v1.example.json) |

| Payload field | Type | Required |
|---|---|---|
| `chargerId` | UUID | yes |
| `stationId` | UUID | yes |
| `recoveredAt` | timestamp (UTC) | yes |

### `grid.capacity.changed`

Feeder capacity limit changed. If it was reduced below committed power, curtailment was already applied in the same DB transaction (`curtailmentApplied=true`).

| Attribute | Value |
|---|---|
| Topic | `gridpulse.grid.events.v1` |
| Producer | Grid Capacity Service |
| Consumers | Allocation Service (re-evaluates waiting queue); Incident & Recovery Service (opens/resolves CAPACITY_REDUCTION) |
| Aggregate | Feeder (`aggregateId` = feederId) |
| Partition key | `feederId` |
| Ordering | Total order per `feederId`; none across keys. |
| Duplicate handling | Dedup on `eventId`. Effects are also state-guarded (idempotent transitions). |
| Schema | [`grid.capacity.changed.v1.schema.json`](events/schemas/grid.capacity.changed.v1.schema.json) |
| Example | [`grid.capacity.changed.v1.example.json`](events/examples/grid.capacity.changed.v1.example.json) |

| Payload field | Type | Required |
|---|---|---|
| `feederId` | UUID | yes |
| `feederVersion` | integer >= 0 | yes |
| `previousCapacityKw` | number >= 0 | yes |
| `newCapacityKw` | number >= 0 | yes |
| `committedKw` | number >= 0 | yes |
| `availableKw` | number >= 0 | yes |
| `reason` | enum: `CONFIGURED`, `TRANSFORMER_DERATE`, `RESTORED`, `SIMULATED_FAULT` | yes |
| `curtailmentApplied` | boolean | yes |

### `grid.reservation.adjusted`

A confirmed or held reservation was reduced (but not below its minKw) to satisfy a capacity reduction.

| Attribute | Value |
|---|---|
| Topic | `gridpulse.grid.events.v1` |
| Producer | Grid Capacity Service |
| Consumers | Charging Session Service (updates allocated power of the session) |
| Aggregate | Feeder (`aggregateId` = feederId) |
| Partition key | `feederId` |
| Ordering | Total order per `feederId`; none across keys. |
| Duplicate handling | Dedup on `eventId`. Effects are also state-guarded (idempotent transitions). |
| Schema | [`grid.reservation.adjusted.v1.schema.json`](events/schemas/grid.reservation.adjusted.v1.schema.json) |
| Example | [`grid.reservation.adjusted.v1.example.json`](events/examples/grid.reservation.adjusted.v1.example.json) |

| Payload field | Type | Required |
|---|---|---|
| `reservationId` | UUID | yes |
| `sessionId` | UUID | yes |
| `feederId` | UUID | yes |
| `previousKw` | number >= 0 | yes |
| `newKw` | number >= 0 | yes |
| `reason` | enum: `CAPACITY_CURTAILMENT` | yes |

### `grid.reservation.released`

A reservation stopped holding capacity.

| Attribute | Value |
|---|---|
| Topic | `gridpulse.grid.events.v1` |
| Producer | Grid Capacity Service |
| Consumers | Allocation Service (re-evaluates waiting queue; cleans claim on EXPIRED/REVOKED_CAPACITY); Charging Session Service (acts on EXPIRED/REVOKED_CAPACITY) |
| Aggregate | Feeder (`aggregateId` = feederId) |
| Partition key | `feederId` |
| Ordering | Total order per `feederId`; none across keys. |
| Duplicate handling | Dedup on `eventId`. Effects are also state-guarded (idempotent transitions). |
| Schema | [`grid.reservation.released.v1.schema.json`](events/schemas/grid.reservation.released.v1.schema.json) |
| Example | [`grid.reservation.released.v1.example.json`](events/examples/grid.reservation.released.v1.example.json) |

| Payload field | Type | Required |
|---|---|---|
| `reservationId` | UUID | yes |
| `sessionId` | UUID | yes |
| `feederId` | UUID | yes |
| `releasedKw` | number >= 0 | yes |
| `reason` | enum: `SESSION_ENDED`, `EXPIRED`, `REVOKED_CAPACITY`, `ALLOCATION_ABORTED`, `MANUAL_RECONCILIATION` | yes |

### `allocation.created`

Allocation succeeded: charger claimed (HELD) and grid capacity reserved (HELD).

| Attribute | Value |
|---|---|
| Topic | `gridpulse.allocation.events.v1` |
| Producer | Allocation Service |
| Consumers | Charging Session Service (RESERVED, then confirms reservation) |
| Aggregate | Session (`aggregateId` = sessionId) |
| Partition key | `sessionId` |
| Ordering | Total order per `sessionId`; none across keys. |
| Duplicate handling | Dedup on `eventId`. Effects are also state-guarded (idempotent transitions). |
| Schema | [`allocation.created.v1.schema.json`](events/schemas/allocation.created.v1.schema.json) |
| Example | [`allocation.created.v1.example.json`](events/examples/allocation.created.v1.example.json) |

| Payload field | Type | Required |
|---|---|---|
| `allocationId` | UUID | yes |
| `sessionId` | UUID | yes |
| `vehicleId` | UUID | yes |
| `stationId` | UUID | yes |
| `chargerId` | UUID | yes |
| `feederId` | UUID | yes |
| `reservationId` | UUID | yes |
| `grantedPowerKw` | number > 0 | yes |
| `energyRequestedKwh` | number > 0 | yes |
| `reservationExpiresAt` | timestamp (UTC) | yes |
| `algorithmVersion` | string | yes |
| `attempt` | integer >= 1 | no (CP-2; absent = 1) - the allocation round this answers, same meaning as `allocation.rejected.attempt` |

### `allocation.rejected`

Allocation could not be completed now. `retryable=true` means Allocation keeps the request queued.

| Attribute | Value |
|---|---|
| Topic | `gridpulse.allocation.events.v1` |
| Producer | Allocation Service |
| Consumers | Charging Session Service (WAITING if retryable, else FAILED) |
| Aggregate | Session (`aggregateId` = sessionId) |
| Partition key | `sessionId` |
| Ordering | Total order per `sessionId`; none across keys. |
| Duplicate handling | Dedup on `eventId`. Effects are also state-guarded (idempotent transitions). |
| Schema | [`allocation.rejected.v1.schema.json`](events/schemas/allocation.rejected.v1.schema.json) |
| Example | [`allocation.rejected.v1.example.json`](events/examples/allocation.rejected.v1.example.json) |

| Payload field | Type | Required |
|---|---|---|
| `sessionId` | UUID | yes |
| `attempt` | integer >= 0 | yes |
| `reason` | enum: `NO_CAPACITY`, `NO_CHARGER_AVAILABLE`, `VEHICLE_UNKNOWN`, `GRID_UNAVAILABLE`, `STATION_UNAVAILABLE`, `DEADLINE_INFEASIBLE`, `DEADLINE_PASSED` | yes |
| `retryable` | boolean | yes |

### `charging.requested`

A charging session was accepted (durably stored). Re-published with a higher `attempt` when the session must be re-allocated.

| Attribute | Value |
|---|---|
| Topic | `gridpulse.session.events.v1` |
| Producer | Charging Session Service |
| Consumers | Allocation Service |
| Aggregate | Session (`aggregateId` = sessionId) |
| Partition key | `sessionId` |
| Ordering | Total order per `sessionId`; none across keys. |
| Duplicate handling | Dedup on `eventId`. Effects are also state-guarded (idempotent transitions). |
| Schema | [`charging.requested.v1.schema.json`](events/schemas/charging.requested.v1.schema.json) |
| Example | [`charging.requested.v1.example.json`](events/examples/charging.requested.v1.example.json) |

| Payload field | Type | Required |
|---|---|---|
| `sessionId` | UUID | yes |
| `vehicleId` | UUID | yes |
| `stationId` | UUID | no (nullable) |
| `initialSocPercent` | number 0-100 | yes |
| `targetSocPercent` | number 0-100 | yes |
| `departureAt` | timestamp (UTC) | yes |
| `attempt` | integer >= 0 | yes |
| `requestedAt` | timestamp (UTC) | yes |

### `charging.started`

Reservation confirmed; session is CHARGING.

| Attribute | Value |
|---|---|
| Topic | `gridpulse.session.events.v1` |
| Producer | Charging Session Service |
| Consumers | Metering Service (session context); Station Service (confirms charger claim); Incident & Recovery Service |
| Aggregate | Session (`aggregateId` = sessionId) |
| Partition key | `sessionId` |
| Ordering | Total order per `sessionId`; none across keys. |
| Duplicate handling | Dedup on `eventId`. Effects are also state-guarded (idempotent transitions). |
| Schema | [`charging.started.v1.schema.json`](events/schemas/charging.started.v1.schema.json) |
| Example | [`charging.started.v1.example.json`](events/examples/charging.started.v1.example.json) |

| Payload field | Type | Required |
|---|---|---|
| `sessionId` | UUID | yes |
| `vehicleId` | UUID | yes |
| `stationId` | UUID | yes |
| `chargerId` | UUID | yes |
| `feederId` | UUID | yes |
| `reservationId` | UUID | yes |
| `allocatedPowerKw` | number > 0 | yes |
| `energyRequestedKwh` | number > 0 | yes |
| `startedAt` | timestamp (UTC) | yes |

### `charging.paused`

Session paused. Reservation is retained for the configured pause grace period.

| Attribute | Value |
|---|---|
| Topic | `gridpulse.session.events.v1` |
| Producer | Charging Session Service |
| Consumers | Metering Service; Incident & Recovery Service |
| Aggregate | Session (`aggregateId` = sessionId) |
| Partition key | `sessionId` |
| Ordering | Total order per `sessionId`; none across keys. |
| Duplicate handling | Dedup on `eventId`. Effects are also state-guarded (idempotent transitions). |
| Schema | [`charging.paused.v1.schema.json`](events/schemas/charging.paused.v1.schema.json) |
| Example | [`charging.paused.v1.example.json`](events/examples/charging.paused.v1.example.json) |

| Payload field | Type | Required |
|---|---|---|
| `sessionId` | UUID | yes |
| `reason` | enum: `STATION_OFFLINE`, `CHARGER_FAULTED`, `VEHICLE_REQUEST` | yes |
| `pausedAt` | timestamp (UTC) | yes |
| `reservationRetained` | boolean | yes |

### `charging.resumed`

Paused session is CHARGING again.

| Attribute | Value |
|---|---|
| Topic | `gridpulse.session.events.v1` |
| Producer | Charging Session Service |
| Consumers | Metering Service |
| Aggregate | Session (`aggregateId` = sessionId) |
| Partition key | `sessionId` |
| Ordering | Total order per `sessionId`; none across keys. |
| Duplicate handling | Dedup on `eventId`. Effects are also state-guarded (idempotent transitions). |
| Schema | [`charging.resumed.v1.schema.json`](events/schemas/charging.resumed.v1.schema.json) |
| Example | [`charging.resumed.v1.example.json`](events/examples/charging.resumed.v1.example.json) |

| Payload field | Type | Required |
|---|---|---|
| `sessionId` | UUID | yes |
| `allocatedPowerKw` | number > 0 | yes |
| `resumedAt` | timestamp (UTC) | yes |

### `charging.completed`

Target reached. Terminal.

| Attribute | Value |
|---|---|
| Topic | `gridpulse.session.events.v1` |
| Producer | Charging Session Service |
| Consumers | Grid Capacity Service (releases reservation); Station Service (releases charger claim); Allocation Service (drops queued request); Metering Service (finalizes session) |
| Aggregate | Session (`aggregateId` = sessionId) |
| Partition key | `sessionId` |
| Ordering | Total order per `sessionId`; none across keys. |
| Duplicate handling | Dedup on `eventId`. Effects are also state-guarded (idempotent transitions). |
| Schema | [`charging.completed.v1.schema.json`](events/schemas/charging.completed.v1.schema.json) |
| Example | [`charging.completed.v1.example.json`](events/examples/charging.completed.v1.example.json) |

| Payload field | Type | Required |
|---|---|---|
| `sessionId` | UUID | yes |
| `vehicleId` | UUID | yes |
| `stationId` | UUID | no (nullable) |
| `chargerId` | UUID | no (nullable) |
| `feederId` | UUID | no (nullable) |
| `reservationId` | UUID | no (nullable) |
| `deliveredEnergyKwh` | number >= 0 | yes |
| `finalSocPercent` | number 0-100 | yes |
| `completedAt` | timestamp (UTC) | yes |

### `charging.failed`

Session failed. Terminal.

| Attribute | Value |
|---|---|
| Topic | `gridpulse.session.events.v1` |
| Producer | Charging Session Service |
| Consumers | Grid Capacity Service (releases reservation); Station Service (releases charger claim); Allocation Service (drops queued request); Metering Service (finalizes session); Incident & Recovery Service (opens SESSION_STUCK/other incidents for non-user causes) |
| Aggregate | Session (`aggregateId` = sessionId) |
| Partition key | `sessionId` |
| Ordering | Total order per `sessionId`; none across keys. |
| Duplicate handling | Dedup on `eventId`. Effects are also state-guarded (idempotent transitions). |
| Schema | [`charging.failed.v1.schema.json`](events/schemas/charging.failed.v1.schema.json) |
| Example | [`charging.failed.v1.example.json`](events/examples/charging.failed.v1.example.json) |

| Payload field | Type | Required |
|---|---|---|
| `sessionId` | UUID | yes |
| `vehicleId` | UUID | yes |
| `stationId` | UUID | no (nullable) |
| `chargerId` | UUID | no (nullable) |
| `feederId` | UUID | no (nullable) |
| `reservationId` | UUID | no (nullable) |
| `reason` | enum: `ALLOCATION_ATTEMPTS_EXHAUSTED`, `DEADLINE_PASSED`, `PAUSE_TIMEOUT`, `STATION_FAILURE`, `INTERNAL` | yes |
| `previousStatus` | enum: `REQUESTED`, `WAITING`, `RESERVED`, `CHARGING`, `PAUSED` | yes |
| `failedAt` | timestamp (UTC) | yes |

### `charging.cancelled`

Session cancelled. Terminal.

| Attribute | Value |
|---|---|
| Topic | `gridpulse.session.events.v1` |
| Producer | Charging Session Service |
| Consumers | Grid Capacity Service (releases reservation); Station Service (releases charger claim); Allocation Service (drops queued request); Metering Service (finalizes session) |
| Aggregate | Session (`aggregateId` = sessionId) |
| Partition key | `sessionId` |
| Ordering | Total order per `sessionId`; none across keys. |
| Duplicate handling | Dedup on `eventId`. Effects are also state-guarded (idempotent transitions). |
| Schema | [`charging.cancelled.v1.schema.json`](events/schemas/charging.cancelled.v1.schema.json) |
| Example | [`charging.cancelled.v1.example.json`](events/examples/charging.cancelled.v1.example.json) |

| Payload field | Type | Required |
|---|---|---|
| `sessionId` | UUID | yes |
| `vehicleId` | UUID | yes |
| `stationId` | UUID | no (nullable) |
| `chargerId` | UUID | no (nullable) |
| `feederId` | UUID | no (nullable) |
| `reservationId` | UUID | no (nullable) |
| `reason` | enum: `USER_CANCELLED`, `VEHICLE_DISCONNECTED`, `OPERATOR`, `RECONCILIATION` | yes |
| `previousStatus` | enum: `REQUESTED`, `WAITING`, `RESERVED`, `CHARGING`, `PAUSED` | yes |
| `cancelledAt` | timestamp (UTC) | yes |

### `meter.reading.recorded`

Raw reading emitted by a (simulated) charger. Not produced by a business service; the schema is owned by Metering. Idempotency key is (sessionId, seq).

| Attribute | Value |
|---|---|
| Topic | `gridpulse.telemetry.raw.v1` |
| Producer | Simulated charger device (simulator) |
| Consumers | Metering Service |
| Aggregate | ChargingSession (`aggregateId` = sessionId) |
| Partition key | `sessionId` |
| Ordering | Per sessionId; `seq` is monotonic per session so gaps/reordering are detectable. |
| Duplicate handling | Dedup on unique (`sessionId`,`seq`); `eventId` not required to be stable. Effects are also state-guarded (idempotent transitions). |
| Schema | [`meter.reading.recorded.v1.schema.json`](events/schemas/meter.reading.recorded.v1.schema.json) |
| Example | [`meter.reading.recorded.v1.example.json`](events/examples/meter.reading.recorded.v1.example.json) |

| Payload field | Type | Required |
|---|---|---|
| `sessionId` | UUID | yes |
| `chargerId` | UUID | yes |
| `seq` | integer >= 0 | yes |
| `measuredAt` | timestamp (UTC) | yes |
| `powerKw` | number >= 0 | yes |
| `cumulativeEnergyKwh` | number >= 0 | yes |
| `socPercent` | number 0-100 | yes |

### `meter.progress.updated`

Roll-up of the latest reading per session, emitted at most once per `metering.progress.min-interval-sec` of wall-clock time per session.

| Attribute | Value |
|---|---|
| Topic | `gridpulse.metering.progress.v1` |
| Producer | Metering Service |
| Consumers | Charging Session Service (completion detection); Incident & Recovery Service (telemetry-gap detection) |
| Aggregate | ChargingSession (`aggregateId` = sessionId) |
| Partition key | `sessionId` |
| Ordering | Total order per `sessionId`; none across keys. |
| Duplicate handling | Dedup on `eventId`. Effects are also state-guarded (idempotent transitions). |
| Schema | [`meter.progress.updated.v1.schema.json`](events/schemas/meter.progress.updated.v1.schema.json) |
| Example | [`meter.progress.updated.v1.example.json`](events/examples/meter.progress.updated.v1.example.json) |

| Payload field | Type | Required |
|---|---|---|
| `sessionId` | UUID | yes |
| `chargerId` | UUID | yes |
| `feederId` | UUID | yes |
| `deliveredEnergyKwh` | number >= 0 | yes |
| `socPercent` | number 0-100 | yes |
| `powerKw` | number >= 0 | yes |
| `lastSeq` | integer >= 0 | yes |
| `measuredAt` | timestamp (UTC) | yes |

### `incident.created`

An incident was opened.

| Attribute | Value |
|---|---|
| Topic | `gridpulse.incident.events.v1` |
| Producer | Incident & Recovery Service |
| Consumers | Station Service (acts only on type=TELEMETRY_SILENT: marks the charger faulted) |
| Aggregate | Incident (`aggregateId` = incidentId) |
| Partition key | `incidentId` |
| Ordering | Total order per `incidentId`; none across keys. |
| Duplicate handling | Dedup on `eventId`. Effects are also state-guarded (idempotent transitions). |
| Schema | [`incident.created.v1.schema.json`](events/schemas/incident.created.v1.schema.json) |
| Example | [`incident.created.v1.example.json`](events/examples/incident.created.v1.example.json) |

| Payload field | Type | Required |
|---|---|---|
| `incidentId` | UUID | yes |
| `type` | enum: `STATION_OUTAGE`, `CHARGER_FAULT`, `CAPACITY_REDUCTION`, `TELEMETRY_SILENT`, `SESSION_STUCK`, `CONSUMER_DLQ`, `RESERVATION_ORPHAN` | yes |
| `severity` | enum: `LOW`, `MEDIUM`, `HIGH`, `CRITICAL` | yes |
| `subjectType` | enum: `STATION`, `CHARGER`, `FEEDER`, `SESSION`, `TOPIC` | yes |
| `subjectId` | string | yes |
| `openedAt` | timestamp (UTC) | yes |
| `summary` | string | yes |

### `incident.resolved`

An incident was resolved.

| Attribute | Value |
|---|---|
| Topic | `gridpulse.incident.events.v1` |
| Producer | Incident & Recovery Service |
| Consumers | Station Service (acts only on type=TELEMETRY_SILENT: marks the charger recovered) |
| Aggregate | Incident (`aggregateId` = incidentId) |
| Partition key | `incidentId` |
| Ordering | Total order per `incidentId`; none across keys. |
| Duplicate handling | Dedup on `eventId`. Effects are also state-guarded (idempotent transitions). |
| Schema | [`incident.resolved.v1.schema.json`](events/schemas/incident.resolved.v1.schema.json) |
| Example | [`incident.resolved.v1.example.json`](events/examples/incident.resolved.v1.example.json) |

| Payload field | Type | Required |
|---|---|---|
| `incidentId` | UUID | yes |
| `type` | enum: `STATION_OUTAGE`, `CHARGER_FAULT`, `CAPACITY_REDUCTION`, `TELEMETRY_SILENT`, `SESSION_STUCK`, `CONSUMER_DLQ`, `RESERVATION_ORPHAN` | yes |
| `subjectType` | enum: `STATION`, `CHARGER`, `FEEDER`, `SESSION`, `TOPIC` | yes |
| `subjectId` | string | yes |
| `resolvedAt` | timestamp (UTC) | yes |
| `resolution` | enum: `AUTO_RECOVERED`, `REPAIRED_BY_RECONCILIATION`, `MANUAL` | yes |
| `timeToRecoverSec` | number >= 0 | yes |

