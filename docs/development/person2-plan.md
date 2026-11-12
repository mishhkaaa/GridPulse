# Person 2 Plan - Simulation, Events and Resilience

Owns: Vehicle, Station, Metering, Incident & Recovery; Python simulator; Kafka pipelines and replay; chaos and recovery experiments. Shared tasks (SH-xx) are in [integration-plan](integration-plan.md).

**Legend** as in [person1-plan](person1-plan.md): effort = focused days (estimate), scope M/F/S, type I/C/X/V.

**Person 2 can start immediately** without waiting for any Person 1 algorithm: Vehicle, the messaging library, Station, Metering and the simulator core depend only on contracts that already exist in this repository.

## What Person 2 needs from Person 1 (and what removes the wait)

| Need | From | Contract | Stub until real |
|---|---|---|---|
| Web package (problem-details, correlation filter) | P1-03 (W1) | [error-handling](../contracts/error-handling.md) | copy of the documented behaviour in Vehicle; swap when available |
| Grid feeder/capacity APIs for the simulator and reconciliation | P1-01/02/04 | [grid-capacity-service.yaml](../contracts/openapi/grid-capacity-service.yaml) | Prism mock (`scripts/mock-up` task, see [parallel-workflow §5](parallel-workflow.md)) |
| Session APIs for the simulator and reconciliation | P1-06..08 | [charging-session-service.yaml](../contracts/openapi/charging-session-service.yaml) | Prism mock |
| `charging.*`, `allocation.*`, `grid.*` events for Metering/Station/Incident | P1 services | schemas + examples | fixtures published to Kafka by a script |
| Invariant checkers for recovery validation | P1-14 | checker interface (functions over public APIs) | write P2-16 orchestration first; plug in checkers at W10 |

## Tasks

### P2-01 Vehicle Service (template service) - 2 d - M - I
- Prereq: SH-02, SH-03. Files: `services/vehicle-service/**`, `services/vehicle-service/README.md` (conventions for the others). Contracts: [vehicle API](../contracts/openapi/vehicle-service.yaml); publishes `vehicle.registered|updated`.
- Acceptance: CRUD per OpenAPI, optimistic locking, idempotent POST, Flyway, outbox, metrics, Eureka, Dockerfile-ready.
- Tests: unit + Testcontainers (PG, Kafka); event validated against JSON Schema. Needs from P1: P1-03 web package (copy until then).

### P2-03 `libs/gridpulse-platform` messaging package - 4.5 d - M - I
- Files: `libs/gridpulse-platform/src/.../messaging/{OutboxWriter, OutboxRelay, IdempotentListenerSupport, DeadLetterRecoverer, TraceHeaders, EventEnvelope, SchemaAssertions}` and `src/test` helpers. DDL as in [04 §2.8](../architecture/04-data-architecture.md).
- Acceptance: [05 §6](../architecture/05-consistency-and-transactions.md) and [03 §5](../architecture/03-communication-patterns.md): atomic outbox write, `SKIP LOCKED` relay with per-key order, idempotent consumer (`processed_events` in same TX), retry 3x then `<topic>.dlq` with headers, `traceparent` stored in outbox and restored on publish, `eventId`/envelope builder, `SchemaAssertions` test helper validating payloads against `docs/contracts/events/schemas`. Documented usage in the library README.
- Tests: kill relay between ack and mark; duplicate delivery; poison message; ordering per key; relay with 2 instances.
- Needs from P1: P1 reviews API (W1), adopts in W4 (P1-04/06).

### P2-02 Station Service: registry, claims, derived status - 3 d - M - I
- Prereq: P2-01 conventions, P2-03 for events. Contracts: [station API](../contracts/openapi/station-service.yaml); publishes `station.registered`; consumes `charging.started|completed|failed|cancelled`.
- Acceptance: INV-3 via partial unique indexes; claim TTL expiry; derived charger status; idempotent claim and release.
- Tests: 100 concurrent claims -> one winner; TTL; terminal event releases claim. Needs from P1: none (Allocation uses it later).

### P2-04 Station liveness and fault handling - 2 d - M - I
- Prereq: P2-02. Redis heartbeats ZSET, detector, startup grace, `offline|online`, charger `fault|recover`, consumes `incident.created|resolved` (TELEMETRY_SILENT).
- Acceptance: [station-service §9](../services/station-service.md); no false offline after Redis loss.
- Tests: clock-injected unit; Redis flush integration test. Needs from P1: none.

### P2-05 Metering: ingest pipeline - 3 d - M - I
- Contracts: consumes `meter.reading.recorded`; schema. Files: `services/metering-service/**` (consumer, batch insert, partition manager, `session_meter_state`).
- Acceptance: idempotent bulk insert, gap counting, daily partitions + retention, poison -> DLQ, backpressure (pause on pool saturation).
- Tests: 10 000 readings with duplicates; kill mid-batch; partition rollover. Needs from P1: none (producer is the simulator or a fixture script).

### P2-06 Metering: progress events, context, read API, Redis load - 2 d - M - C
- Prereq: P2-05. Consumes `charging.started|paused|resumed|completed|failed|cancelled`; publishes `meter.progress.updated` (rate-limited); `GET /metering/*`.
- Acceptance: [metering-service §8](../services/metering-service.md) incl. parking readings without context; `stale` flag.
- Tests: reading-before-context, late data, rate limiter. Needs from P1: `charging.*` events (fixtures until P1-07).

### P2-07 Simulator core - 3.5 d - M - I
- Files: `simulator/**` per [simulator/README](../../simulator/README.md): scenario validation against the JSON Schema, seeded plan generator (pure), clock/time mapping, REST clients (feeders, stations, vehicles, sessions, heartbeats).
- Acceptance: `plan` is deterministic (same hash twice, different seed differs); `validate` rejects bad scenarios; setup phase creates topology through the gateway or direct service URLs.
- Tests: pytest determinism, distribution bounds, schema validation, REST client against Prism/mock servers. Needs from P1: OpenAPI only (mocks). Decision OD-07 (Kafka client library) resolved here.

### P2-08 Simulator physics, telemetry producer, heartbeats - 2.5 d - M - C
- Prereq: P2-07, P2-05. Charging curve (constant power then taper above ~80 % SoC, bounded by granted kW), readings with monotonic `seq`, producer to `gridpulse.telemetry.raw.v1`, heartbeats, disconnect/fault injection.
- Acceptance: readings validate against schema; energy integrates correctly (unit tests); `loadMultiplier` works; honours `speed`.
- Tests: physics unit tests; integration with Metering on real Kafka. Needs from P1: sessions API to learn granted power (mock first).

### P2-09 Scenario library and end-to-end smoke - 1.5 d - M - C
- Files: `simulator/scenarios/*.json` (8 scenarios in [simulator/README](../../simulator/README.md)), validated in CI by `validate-contracts.py`. Acceptance: each scenario validates, plans are deterministic, scenario 1 runs against the integrated system at IC2.

### P2-10 Incident & Recovery: incidents and detectors - 3 d - M - C
- Prereq: P2-03. Rules table in [incident-recovery-service §5](../services/incident-recovery-service.md); `incident.created|resolved`; telemetry-silent and stuck-session detectors; API.
- Tests: rule table tests; unique-open index; Station contract test for TELEMETRY_SILENT. Needs from P1: `charging.*`, `grid.capacity.changed` fixtures.

### P2-11 Incident & Recovery: reconciliation R1-R5 - 3 d - M - C
- Prereq: P2-10; Grid/Session/Station list+repair APIs (mocks, then real). Acceptance: [05 §7](../architecture/05-consistency-and-transactions.md) incl. two-observation rule, dry-run, single-run lock, findings stored.
- Tests: WireMock inconsistent states -> exact repair calls. Needs from P1: Grid/Session list endpoints (OpenAPI mock until P1-02/06).

### P2-12 DLQ replay API and offset-reset tooling - 1.5 d - F - I
- Files: replay endpoints in Incident, `scripts/kafka-reset-offsets.sh`. Acceptance: ledger prevents double replay; documented procedure in [recovery-consistency](../experiments/recovery-consistency.md).

### P2-14 Grafana: Kafka & Events dashboard - 1 d - F - I
### P2-18 Grafana: Resilience & Chaos dashboard - 1 d - F - I
- Contract: [07 §6](../architecture/07-observability.md). Acceptance: panels from real metrics, kill/restart annotations visible.

### P2-15 Chaos experiment tooling (Experiment 5) - 2.5 d - M - X
- Files: `tests/chaos/{chaos.py, scenarios/*.yaml, README.md}`. Kills/restarts Allocation, Station and Metering (Docker `stop`/`kill`, or process kill in dev), writes Grafana annotations, records timestamps; optional Grid.
- Acceptance: reproducible runs per [chaos-testing](../experiments/chaos-testing.md); raw output in the documented format.
- Needs from P1: services runnable (IC3).

### P2-16 Recovery orchestration and validation (Experiment 6) - 1.5 d - M - V
- Files: `tests/consistency/recovery/*`. Uses P1-14 checkers; adds duplicate-event injection and convergence waits. Acceptance per [recovery-consistency](../experiments/recovery-consistency.md).

### P2-17 Soak runner and analysis (Experiment 4) - 1.5 d - M - V
- Files: `tests/performance/soak/*`: runs simulator long scenario, samples `docker stats`/Prometheus, detects trend (memory growth, throughput drift, lag, errors). Acceptance per [soak-testing](../experiments/soak-testing.md).

## Shared tasks led or co-owned by Person 2
SH-01 (0.5), SH-02 Kafka/OTel hello (1), SH-03 (0.5), SH-04 reviewer (0.5), **SH-05 tracing lead (2.5)**, SH-06 (0.5), SH-07 integration harness co-owner (0.5), SH-08 incident/telemetry views and simulator controls (1), **SH-09 full-stack compose lead (1.5)**, SH-10 (0.5), SH-11 (3), SH-12 (1.5).

## Totals
See [roadmap §2](roadmap.md).

## Person 2 first-week checklist
1. SH-01: read `docs/architecture/03-*`, `04-*`, `05-*` and the event catalog; raise objections.
2. SH-02 (Kafka/OTel hello), then P2-01 (Vehicle) in parallel with P2-03.
3. Agree the `OutboxWriter`/`EventPublisher` interfaces with Person 1 (30-minute call, write the result in `libs/gridpulse-platform/README.md`).
