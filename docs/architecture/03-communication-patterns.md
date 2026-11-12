# 03 - Communication Patterns

## 1. Decision rule: sync vs async

Use **synchronous REST** only when the caller must know the outcome *before it can safely proceed* and a wrong guess is unsafe (capacity, exclusivity). Use **Kafka events** for notification of facts that other services react to, where the reaction may lag, be retried and be replayed. We do not use Kafka for request/response and we do not use REST for broadcasting. Rationale: [ADR-0005](../decisions/0005-hybrid-sync-async-communication.md).

## 2. Interaction catalogue

Timeouts are per-attempt; "retry" = bounded, exponential backoff with jitter (initial 100 ms, x2, max 2 retries) and **only for idempotent calls** (all calls below are). Circuit breaker defaults (Resilience4j): sliding window 20 calls, failure-rate threshold 50 %, open for 10 s, 3 half-open probes. Values are configuration, tuned during experiments.

### 2.1 Synchronous

| # | Caller -> Callee | Call | Why sync | Timeout / retry | On failure | Consistency |
|---|---|---|---|---|---|---|
| S1 | Client/Simulator -> Gateway -> Session | `POST /sessions` (Idempotency-Key) | Client needs durable accept + id | gateway 3 s; client retries same key | 5xx -> nothing was stored (single local txn) or stored and replay returns it | Strong (local txn: session row + outbox row) |
| S2 | Allocation -> Grid | `POST /reservations` (requestId) | Capacity decision must be authoritative before announcing | 800 ms, 1 retry, CB | Reject `GRID_UNAVAILABLE` (retryable). **Never** assume capacity. Release claim. | Strong (feeder row lock) |
| S3 | Allocation -> Station | `POST /chargers/{id}/claims` | Exclusivity of a physical charger | 500 ms, 1 retry, CB | Try next candidate charger (max 3), else reject `STATION_UNAVAILABLE` | Strong (partial unique index) |
| S4 | Session -> Grid | `POST /reservations/{id}/confirm` | Session must not enter CHARGING without confirmed capacity | 800 ms, 2 retries, CB | Session stays RESERVED; scheduler retries until reservation TTL; then WAITING | Strong |
| S5 | Allocation -> Grid / Station | `DELETE` reservation / claim (compensation) | Best-effort cleanup after partial failure | 500 ms, 2 retries | Leave to TTL expiry (HELD reservation 30 s, HELD claim 60 s) and reconciliation | Eventually (bounded by TTL) |
| S6 | Incident -> Grid / Session / Station | read lists + repair calls | Reconciliation must use owner APIs | 2 s, 1 retry | Finding recorded as `FAILED`, retried next run | Eventually |
| S7 | Gateway -> any | routing | edge | 3 s, no retry for non-GET | 503 problem+json | n/a |

### 2.2 Asynchronous (Kafka)

Full list with payloads: [event-catalog](../contracts/event-catalog.md). Summary of who reacts to what:

| Producer | Event(s) | Consumers -> reaction |
|---|---|---|
| Session | `charging.requested` | Allocation -> evaluate/queue |
| Allocation | `allocation.created` | Session -> RESERVED, then S4 |
| Allocation | `allocation.rejected` | Session -> WAITING (retryable) or FAILED |
| Session | `charging.started` | Metering (context), Station (confirm claim), Incident |
| Session | `charging.paused/resumed` | Metering, Incident (paused only) |
| Session | `charging.completed/failed/cancelled` | Grid (release reservation), Station (release claim), Allocation (drop queue entry), Metering (finalize); Incident (failed only) |
| Grid | `grid.capacity.changed` | Allocation (re-evaluate queue), Incident |
| Grid | `grid.reservation.adjusted` | Session (update allocated kW) |
| Grid | `grid.reservation.released` | Allocation, Session (act on `EXPIRED`/`REVOKED_CAPACITY`) |
| Station | `station.offline/online`, `charger.faulted/recovered`, `station.registered` | Allocation (read model), Session (pause on offline/faulted, resume on online/recovered), Incident |
| Vehicle | `vehicle.registered/updated` | Allocation (read model) |
| Simulator (device) | `meter.reading.recorded` | Metering |
| Metering | `meter.progress.updated` | Session (completion), Incident (telemetry gap) |
| Incident | `incident.created/resolved` | Station (only `TELEMETRY_SILENT`) |

## 3. Charging request - end to end

```mermaid
sequenceDiagram
  autonumber
  participant C as Client / Simulator
  participant GW as API Gateway
  participant S as Charging Session
  participant K as Kafka
  participant A as Allocation
  participant ST as Station
  participant G as Grid Capacity
  participant M as Metering

  C->>GW: POST /api/v1/sessions (Idempotency-Key)
  GW->>S: forward (X-Correlation-Id, traceparent)
  S->>S: TX: insert session REQUESTED + outbox(charging.requested)
  S-->>C: 202 {sessionId, status: REQUESTED}
  S-)K: charging.requested (outbox relay)
  K-)A: charging.requested
  A->>A: TX: dedupe event, insert allocation_request, pick charger & proposal
  A->>ST: POST /chargers/{id}/claims {sessionId} (S3)
  ST-->>A: 201 claim HELD
  A->>G: POST /reservations {requestId, requestedKw, minKw, priority} (S2)
  G->>G: TX: lock feeder, grant<=available, insert HELD, counter+=granted, outbox
  G-->>A: 201 {reservationId, grantedKw, expiresAt}
  A->>A: TX: save decision + outbox(allocation.created)
  A-)K: allocation.created
  K-)S: allocation.created
  S->>S: TX: REQUESTED/WAITING -> RESERVED
  S->>G: POST /reservations/{id}/confirm (S4)
  G-->>S: 200 CONFIRMED
  S->>S: TX: RESERVED -> CHARGING + outbox(charging.started)
  S-)K: charging.started
  K-)M: charging.started (session context)
  K-)ST: charging.started (claim HELD -> CONFIRMED)
  loop every simulated N seconds
    C-)K: meter.reading.recorded (simulator as device)
    K-)M: reading -> PostgreSQL (dedupe by sessionId+seq)
    M-)K: meter.progress.updated (rate limited)
  end
  K-)S: meter.progress.updated (target reached)
  S->>S: TX: CHARGING -> COMPLETED + outbox(charging.completed)
  S-)K: charging.completed
  K-)G: release reservation (SESSION_ENDED)
  K-)ST: release claim
```

Alternative outcomes at steps 8-12: no capacity -> `allocation.rejected(NO_CAPACITY, retryable)` and Session -> WAITING; capacity partly available -> grant < requested but >= `minKw`; reservation confirm after expiry -> 409 `RESERVATION_EXPIRED` -> WAITING. All in [05](05-consistency-and-transactions.md).

## 4. Kafka event flow

```mermaid
flowchart LR
  subgraph Producers
    VEH[Vehicle]; STA[Station]; GRID[Grid Capacity]; ALLOC[Allocation]; SESS[Session]; MET[Metering]; INC[Incident]; DEV[Simulator as device]
  end
  VEH --> T1[[vehicle.events.v1]]
  STA --> T2[[station.events.v1]]
  GRID --> T3[[grid.events.v1]]
  ALLOC --> T4[[allocation.events.v1]]
  SESS --> T5[[session.events.v1]]
  DEV --> T6[[telemetry.raw.v1]]
  MET --> T7[[metering.progress.v1]]
  INC --> T8[[incident.events.v1]]
  T1 --> ALLOC
  T2 --> ALLOC & SESS & INC
  T3 --> ALLOC & SESS & INC
  T4 --> SESS
  T5 --> ALLOC & GRID & STA & MET & INC
  T6 --> MET
  T7 --> SESS & INC
  T8 --> STA
  T2 -. poison .-> D[[*.dlq topics]]
  T5 -. poison .-> D
  D --> INC
```

(Topic names abbreviated; full names `gridpulse.<stream>.events.v1` etc. in [event-catalog §2](../contracts/event-catalog.md).) The Incident service inspects and replays all `*.dlq` topics.

## 5. Kafka reliability design

| Concern | Decision |
|---|---|
| Topic naming | `gridpulse.<stream>.<kind>.v<major>`; DLQ `<topic>.dlq`. One topic per aggregate stream (ordering by key). |
| Schemas / versioning | JSON envelope + JSON Schema per event type; `schemaVersion` integer; additive-only inside a version; breaking change = new `schemaVersion` dual-published ([contract-change-policy](../contracts/contract-change-policy.md)). No schema registry in the MVP ([ADR-0013](../decisions/0013-topics-per-aggregate-stream.md)). |
| Partition keys | `sessionId` for session/allocation/telemetry/progress; `feederId` for grid; `stationId` for station/charger; `vehicleId`; `incidentId`. |
| Ordering assumption | Only per key. Consumers must tolerate cross-key reordering (e.g. `grid.reservation.released` arriving before `allocation.created` handled by state guards, [05 §6](05-consistency-and-transactions.md)). |
| Producer | `acks=all`, idempotent producer, `retries` effectively unbounded within `delivery.timeout.ms=30s`; business events only from the outbox ([ADR-0007](../decisions/0007-transactional-outbox-polling.md)). |
| Consumer groups | `<service-name>`; `enable.auto.commit=false`, ack mode `RECORD`/manual after DB commit; `max.poll.records` modest (50-200) to keep poll interval safe. |
| Delivery | **At-least-once.** Exactly-once end-to-end is *not* claimed. Idempotency via `processed_events(consumer, event_id)` inserted in the same DB transaction as the effect, plus state-guarded transitions. |
| Retry | In-process: 3 attempts, exponential backoff 200 ms -> 400 ms -> 800 ms for transient errors (DB down, HTTP dependency). Non-retryable (deserialization, schema violation, unknown enum in required field): straight to DLQ. |
| Dead letters | After retries, publish to `<topic>.dlq` with headers `x-dlq-reason`, `x-dlq-exception`, `x-original-topic/partition/offset`, then commit the offset so the partition keeps moving (**poison messages must not block a partition**). Incident service raises `CONSUMER_DLQ` incident when DLQ grows. |
| Replay | (a) DLQ replay: `POST /dlq/{topic}/replay` republishes to the original topic with `x-replay=true`. (b) State rebuild: reset a consumer group's offsets to earliest (script `scripts/kafka-reset-offsets.sh`, P2-12) - safe because consumers are idempotent. Retention (7 d) bounds how far back replay can go. |
| Offsets | Committed per consumer group by Spring Kafka after successful processing. Lost offsets -> `auto.offset.reset=earliest` + idempotency makes reprocessing harmless. |
| Backpressure | Bounded consumer concurrency, `max.poll.records`, pause/resume containers when DB pool or downstream circuit is saturated; lag is the signal (`kafka_consumer_fetch_manager_records_lag`). Telemetry consumer uses batch listener and bulk inserts. Producers (simulator) honour `linger.ms`/`buffer.memory` limits and count `send` failures. |

## 6. Synchronous call hygiene (all services)

- Every outbound client has connect timeout <= 300 ms and read timeout per §2; no unbounded waits.
- Every outbound call carries `X-Correlation-Id`, `traceparent`, and (for POST) the natural or explicit idempotency key.
- Service-to-service calls use Eureka (`lb://service-name`), not the gateway.
- Clients map 5xx/timeouts to `DEPENDENCY_UNAVAILABLE`; 4xx domain errors are **not** retried.
