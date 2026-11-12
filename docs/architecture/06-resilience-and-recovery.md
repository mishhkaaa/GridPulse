# 06 - Resilience and Recovery

Guiding rule: **fail safe, not fail open.** For anything touching capacity, an error means "no" (INV-9 in [05](05-consistency-and-transactions.md)). Availability of *new* allocations is sacrificed before correctness of committed ones.

## 1. Mechanisms and defaults (all configurable via `application.yml`; tuned in experiments)

| Mechanism | Where | Default | Notes |
|---|---|---|---|
| Timeouts | every HTTP client / DB / Redis call | HTTP connect 300 ms; read per [03 §2](03-communication-patterns.md); JDBC `socketTimeout` 5 s; Hikari `connectionTimeout` 1 s | No unbounded waits anywhere. |
| Retry | idempotent HTTP calls only | max 2 retries, exp. backoff 100 ms x2 + jitter | Resilience4j `Retry`; never retry 4xx. |
| Circuit breaker | Allocation->Grid, Allocation->Station, Session->Grid, Incident->all | window 20, 50 % failures, open 10 s, 3 probes | Open circuit = immediate `DEPENDENCY_UNAVAILABLE`; for Allocation that means retryable rejection. |
| Bulkhead | Allocation outbound clients (Grid vs Station separate pools); Gateway per-route | semaphore 20 concurrent per dependency | Justified: slow Station must not starve Grid calls. Not applied elsewhere (YAGNI). |
| Rate limiting | Gateway on `POST /sessions` (stress experiment, optional) | off by default | A knob for Experiment 2/3. |
| Kafka consumer retry / DLQ | all consumers | 3 attempts (200/400/800 ms) then `<topic>.dlq` | [03 §5](03-communication-patterns.md) |
| Outbox | all publishers | relay every 200 ms | survives broker outage: backlog grows, nothing lost |
| Graceful shutdown | all services | `server.shutdown=graceful`, 30 s; stop consumers before closing pools; relay flushes | Prevents duplicate storms on deploy/chaos. |
| Health | all | liveness = JVM up; readiness = DB reachable + Kafka producer usable + (Grid: audit consistent) | Readiness failing removes instance from Eureka traffic (no restart). |
| Startup recovery | all | see §3 | |

## 2. Graceful degradation matrix (what still works when X is down)

| Down | Still works | Degraded / blocked | Safe behaviour |
|---|---|---|---|
| **Grid Capacity** | existing CHARGING sessions continue at granted kW; reads of sessions/vehicles/stations; telemetry | no new allocations (queued, `GRID_UNAVAILABLE`), no confirm (RESERVED sessions wait, then WAITING) | No capacity granted without Grid. |
| **Allocation** | existing sessions; session creation (202, queued in outbox/Kafka) | sessions stay REQUESTED until Allocation returns; backlog consumed on restart | `charging.requested` retained in Kafka (7 d). |
| **Station** | existing sessions; reservations | claims fail -> `STATION_UNAVAILABLE` rejection; no heartbeat detection (stations may look online while dead) | Read model keeps last known state. Incident telemetry-gap detection compensates. |
| **Metering** | charging continues; allocations | progress events stop -> sessions cannot complete; Incident raises `TELEMETRY_SILENT` | Raw telemetry accumulates in Kafka (24 h retention); on restart Metering catches up, sessions complete. |
| **Session** | allocation proposals/reservations expire after TTL (HELD 30 s) | no new sessions (503), no state transitions | Capacity leak bounded by TTL. |
| **Vehicle** | everything except registration/update | new vehicles unknown to Allocation -> `VEHICLE_UNKNOWN` (retryable) | Allocation read model serves known vehicles. |
| **Incident & Recovery** | the entire charging path | no reconciliation, no DLQ replay, no `TELEMETRY_SILENT` detection | Reconciliation catches up on return. |
| **Kafka** | synchronous reads; session creation (outbox accumulates); reservations via REST | all event flows stall; services' readiness stays UP but lag/outbox metrics alarm | Nothing lost; flows resume. |
| **PostgreSQL (one DB)** | other services (separate DBs) | that service fails readiness | No partial writes (transactions). |
| **Redis** | everything business-critical | no liveness detection (Station), `stale=true` load (Metering) | No false offlines (fail-safe). |
| **Gateway / Eureka** | service-to-service calls via cached registry (Eureka client caches) | external clients blocked / new instances not discovered | n/a |

## 3. Startup recovery per service

| Service | On start |
|---|---|
| Grid | Run Flyway; run audit; if inconsistent: stay NOT READY and raise CRITICAL (do not guess); resume sweeper and outbox relay. |
| Allocation | Resume outbox relay; reload `allocation_requests` in `PENDING/WAITING`, re-queue by priority; first tick after jitter; idempotent re-attempt of any request with no decision (same ids). |
| Session | Resume relay; scheduler re-drives `RESERVED` sessions (confirm), `PAUSED` past grace, `WAITING` past departure. |
| Station | Reload stations; rebuild heartbeat ZSET lazily (grace = timeout, **no offline events during the first grace window**); expire HELD claims. |
| Metering | Resume consumer from committed offsets; rebuild Redis load hash from `session_meter_state`; ensure partitions exist for today+2. |
| Incident | Re-open detector state from DB (`session_liveness`), resume reconciliation schedule; do not auto-resolve incidents until fresh data has arrived once. |
| Vehicle | Resume relay. |

## 4. Failure and recovery sequence (example: Allocation crash mid-allocation)

```mermaid
sequenceDiagram
  autonumber
  participant K as Kafka
  participant A as Allocation
  participant ST as Station
  participant G as Grid Capacity
  participant S as Session

  K-)A: charging.requested(session X)
  A->>ST: claim charger C for X
  ST-->>A: 201 HELD
  A->>G: reserve (requestId R = f(X, attempt))
  G-->>A: 201 HELD 7.2 kW (capacity counter += 7.2)
  Note over A: CRASH before committing decision / offset
  Note over G: reservation R HELD, TTL 30 s running
  A->>A: restart (service restarted by Compose/chaos script)
  K-)A: charging.requested(X) redelivered (offset never committed)
  A->>ST: claim charger C for X
  ST-->>A: 200 same claim (idempotent)
  A->>G: reserve (same requestId R)
  G-->>A: 200 same reservation (no double count)
  A->>A: TX: decision + outbox(allocation.created)
  A-)K: allocation.created
  K-)S: allocation.created
  S->>G: confirm R
  G-->>S: 200 CONFIRMED
  Note over G: If the restart took > 30 s, R had already expired (counter -= 7.2, released(EXPIRED) published) and the replay returns R as RELEASED - see below
```

Expiry vs same `requestId`: a released reservation keeps its row, so replaying the same `requestId` after expiry returns that reservation with `status=RELEASED` (never a second grant). Allocation treats this as "try again" and increments its persisted `tryNo`; ids are `requestId = allocationId = UUIDv5(sessionId, "<attempt>:<tryNo>")`, so every try has a distinct, reproducible id and the books stay exact. Test case TC-G-07 covers this.

## 5. Chaos and recovery expectations (what Experiments 5 and 6 assert)

| Killed | Expected observable behaviour | Recovery objective (hypothesis, to be measured) |
|---|---|---|
| Allocation | `charging.requested` lag grows; sessions stay REQUESTED; no reservation leak beyond TTL; no over-allocation | back to steady state < 60 s after restart |
| Station | claims fail -> rejections `STATION_UNAVAILABLE`; heartbeat detection suspended; after restart no spurious offline | < 60 s |
| Metering | telemetry lag grows; no sessions complete during outage; after restart lag drains, completions resume; no duplicate energy | drain time ~ outage x ingest speed-up factor |
| Grid (stretch) | allocations rejected `GRID_UNAVAILABLE`; confirmed sessions unaffected | < 60 s |
| Kafka (stretch) | outbox grows; resumes without loss | < 120 s |

## 6. Fail-safe checklist for code review
1. Does any error path in an allocation/confirm flow end with "assume OK"? (must not)
2. Is every external call bounded by timeout + breaker?
3. Is every retried operation idempotent by a stable key?
4. Is every consumer effect + `processed_events` insert in one transaction?
5. Can a crash between any two statements leave state that a TTL or reconciliation cleans up?
