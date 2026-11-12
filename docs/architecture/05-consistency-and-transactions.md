# 05 - Consistency, Transactions and the Capacity Protocol

This is the most important document in the repository. If code and this document disagree, the code is wrong until an ADR says otherwise.

## 1. Non-negotiable invariants

| ID | Invariant | Enforced by |
|---|---|---|
| **INV-1** | For every feeder, `sum(granted_kw of reservations in HELD or CONFIRMED) <= capacity_kw` at every committed database state. | Grid: per-feeder row lock + counter + DB `CHECK` (§2) |
| **INV-2** | A session has at most one active (HELD/CONFIRMED) reservation. | Grid: partial unique index on `session_id` |
| **INV-3** | A charger has at most one active (HELD/CONFIRMED) claim; a session at most one. | Station: partial unique indexes |
| **INV-4** | A session is CHARGING only while its reservation is CONFIRMED (or was, within the pause grace). Never CHARGING without a confirmed reservation having existed. | Session: CHARGING reachable only via successful `confirm` |
| **INV-5** | Session status changes only along the allowed transitions (§3); terminal states are final. | Session: transition table + optimistic lock |
| **INV-6** | A vehicle has at most one non-terminal session. | Session: partial unique index |
| **INV-7** | An accepted `POST /sessions` is never lost (session row and `charging.requested` outbox row commit atomically). | Session: single local transaction |
| **INV-8** | Processing the same event twice has the same effect as once. | `processed_events` + state guards |
| **INV-9** | When in doubt, **do not allocate**: any failure of Grid/Station/DB during allocation results in rejection/retry, never in assumed capacity. | Allocation + Session control flow (§2.5) |

Everything below exists to keep these true under concurrency, duplicate delivery, crashes and capacity reduction. Tests: [recovery-consistency](../experiments/recovery-consistency.md), `tests/consistency/`.

## 2. Grid capacity ownership and the reservation protocol

### 2.1 Authority
Only the Grid Capacity Service writes `feeders` and `reservations`. The Allocation Service computes a *proposal* (`requestedKw`, `minKw`) but cannot make anything true: capacity exists only once Grid has returned a reservation. Session and Allocation store `reservationId`/`grantedKw` as copies.

### 2.2 Concurrency mechanism (decision: [ADR-0004](../decisions/0004-grid-capacity-row-lock-and-check.md))
**Pessimistic row lock per feeder + maintained counter + CHECK constraint.**

```
BEGIN;
  SELECT capacity_kw, reserved_kw FROM feeders WHERE feeder_id = :f FOR UPDATE;   -- serializes all writers of this feeder
  -- idempotency: if a reservation with request_id exists, return it (no change)
  available   := capacity_kw - reserved_kw
  granted     := min(requestedKw, available)
  if granted < minKw: ROLLBACK; return 409 INSUFFICIENT_CAPACITY
  INSERT reservations(... status=HELD, granted_kw=granted, expires_at=now()+ttl)
  UPDATE feeders SET reserved_kw = reserved_kw + granted, version = version + 1 WHERE feeder_id = :f;
  INSERT outbox_events(...)                                                         -- optional for HELD (no consumer needs it)
COMMIT;
```

Why this is safe: all mutations of one feeder execute one at a time (lock held to commit), so `available` is exact when read. The `CHECK (reserved_kw <= capacity_kw)` is defence in depth: a bug that tries to over-commit fails the statement instead of corrupting state. Optimistic locking was rejected for the reservation hot path because under contention it wastes work in retries and makes the invariant depend on retry code; the lock makes correctness local and obvious. Cost: one feeder is a serialization point (throughput = 1 / critical-section time). Mitigation if Experiment 3 finds it binding: shorter transactions (no outbox write for HELD), then sharding a feeder into sub-pools (stretch). Different feeders never contend.

`reserved_kw` is a counter *derived* from reservation rows. `GET /feeders/{id}/audit` and the scheduled audit recompute `SUM()` and compare; any mismatch is a defect and raises incident `RESERVATION_ORPHAN`/P0.

### 2.3 Reservation sequence (two concurrent requests, one feeder)

```mermaid
sequenceDiagram
  autonumber
  participant A1 as Allocation (request 1)
  participant A2 as Allocation (request 2)
  participant G as Grid Capacity API
  participant DB as grid_db (feeder row)
  participant S as Charging Session
  participant K as Kafka

  par concurrent reserve calls
    A1->>G: POST /reservations {requestId r1, requested 11, min 3.7}
    A2->>G: POST /reservations {requestId r2, requested 11, min 3.7}
  end
  G->>DB: BEGIN, SELECT feeder FOR UPDATE (r1 gets the lock)
  Note over DB: r2 waits on the same row lock
  G->>DB: available = 15 - 0, grant 11, INSERT HELD r1, reserved_kw = 11, COMMIT
  G-->>A1: 201 HELD grantedKw 11, expiresAt +30 s
  G->>DB: r2 acquires lock, available = 15 - 11 = 4, grant 4 (>= min 3.7), reserved_kw = 15, COMMIT
  G-->>A2: 201 HELD grantedKw 4
  Note over DB: a third request now sees available = 0 and gets 409 INSUFFICIENT_CAPACITY (nothing written)
  A1-)K: allocation.created (via Allocation outbox)
  K-)S: allocation.created
  S->>G: POST /reservations/r1/confirm
  G->>DB: lock feeder, status HELD and expires_at > now() ? CONFIRMED
  G-->>S: 200 CONFIRMED
  Note over G,DB: if r2 is never confirmed: sweeper releases it at expiry, reserved_kw -= 4, outbox grid.reservation.released(EXPIRED)
  G-)K: grid.reservation.released (r2, EXPIRED)
```

### 2.3b Reservation state machine

```mermaid
stateDiagram-v2
  [*] --> HELD: create (granted <= available)
  HELD --> CONFIRMED: confirm (before expires_at)
  HELD --> RELEASED: expiry sweep / confirm-after-expiry / DELETE (ALLOCATION_ABORTED)
  CONFIRMED --> RELEASED: session ended / revoked by curtailment / reconciliation
  RELEASED --> [*]
```

| Operation | Behaviour |
|---|---|
| **Create** | Above. `request_id` unique -> duplicate returns the same reservation (200), never reserves twice. |
| **Confirm** | Lock feeder; if reservation HELD and `expires_at > now()` -> CONFIRMED (set `confirmed_at`, clear expiry). Already CONFIRMED -> 200 (idempotent). HELD but expired -> release it (counter -= granted, reason `EXPIRED`), return 409 `RESERVATION_EXPIRED`. RELEASED -> 409 `RESERVATION_RELEASED`. |
| **Release** | Lock feeder; if not RELEASED: status RELEASED, `reserved_kw -= granted_kw`, outbox `grid.reservation.released`. Already RELEASED -> 204 no-op (no second event). |
| **Expiry** | Sweeper every 5 s: for HELD with `expires_at < now()` (batch, `FOR UPDATE SKIP LOCKED` on feeders), release with `EXPIRED`. Confirm re-checks expiry itself, so a late sweeper can never let a stale reservation be confirmed. HELD TTL default 30 s; CONFIRMED has no TTL (it lives until the session ends or reconciliation). |
| **Duplicate requests** | Create by `request_id`; confirm/release idempotent by state. |
| **Stale reservations** | HELD: expire in <= TTL + 5 s. CONFIRMED but session terminal/unknown: found by reconciliation R1 and released via `DELETE ...?reason=MANUAL_RECONCILIATION`. |

### 2.4 Capacity reduction below current allocations
`PUT /feeders/{id}/capacity` (or the simulator's transformer fault) runs in **one transaction under the feeder lock**:

1. If `newCapacity >= reserved_kw`: just set capacity.
2. Else curtail until `reserved_kw <= newCapacity`: order active reservations by `priority ASC, created_at DESC` (lowest priority, newest first). **Pass 1:** reduce each toward `min_kw` (never below) until the sum fits. **Pass 2:** if still above, release reservations (reason `REVOKED_CAPACITY`) in the same order until it fits.
3. Update `feeders(capacity_kw, reserved_kw)` in a single `UPDATE` so the CHECK is evaluated on the final row; write `capacity_changes`; write outbox rows: one `grid.capacity.changed`, `grid.reservation.adjusted` per reduced reservation, `grid.reservation.released` per revoked one.

Consequence: **INV-1 holds at every committed state, including the instant of the reduction** - the limit is never "temporarily" exceeded in the books. Physical draw can lag the books for the few seconds before the Session service applies the new kW (measured in Grafana as `gridpulse_metered_feeder_load_kw` (Metering) minus `gridpulse_feeder_capacity_kw` (Grid); this is the "capacity violation" domain metric, and we report it honestly rather than claim it is zero). Allocation then re-evaluates the waiting queue on `grid.capacity.changed`; Session reacts to `adjusted` (store new kW) and `released(REVOKED_CAPACITY)` (CHARGING -> PAUSED... see §3 and §5).

When capacity is later *increased*, Allocation re-evaluates WAITING requests (priority order). Upward adjustment of already-running sessions is a stretch goal; MVP leaves them at their reduced grant.

### 2.5 Crash analysis for the reserve/claim/confirm flow

Order in Allocation: (1) claim charger, (2) reserve capacity, (3) persist decision + outbox. Compensation on partial failure; TTLs bound any leak.

| Crash / failure point | State left behind | Recovery |
|---|---|---|
| Allocation dies after claim, before reserve | Claim HELD at Station | Event redelivered (offset not committed) -> same `allocationId`; claim call is idempotent (same session) -> continues. If never retried: claim expires (60 s). |
| Allocation dies after reserve, before saving decision | Reservation HELD at Grid | Redelivery -> same `requestId` -> Grid returns same reservation (200) -> continues. If never retried: reservation expires (30 s) and Grid publishes `released(EXPIRED)`. |
| Allocation dies after commit, before `allocation.created` leaves | Outbox row committed | Outbox relay publishes after restart. |
| Grid times out but actually committed | Reservation HELD unknown to Allocation | Retry with same `requestId` returns it. Otherwise expires. Capacity is held for <= TTL (safe direction: over-conservative). |
| Grid unreachable | nothing reserved | Reject `GRID_UNAVAILABLE` (retryable); claim released. **INV-9.** |
| Session dies after confirm, before commit | Reservation CONFIRMED, session RESERVED | Session scheduler re-drives RESERVED sessions: confirm again (idempotent 200) -> CHARGING. |
| Session confirm after TTL | Reservation released by Grid | 409 `RESERVATION_EXPIRED` -> Session WAITING; Allocation (consuming `released(EXPIRED)`) releases the claim and re-queues the request. |
| Session reaches terminal state but `charging.completed` consumer (Grid) is down | Reservation CONFIRMED but session terminal | Kafka retains the event -> Grid releases on recovery; else reconciliation R1. Capacity is held longer (conservative). |
| Grid down for a while | Existing CONFIRMED reservations remain; nothing new granted | Charging continues at granted kW (safe); new requests queue. |

### 2.6 Reconciliation after recovery
Grid itself: on startup and every 5 min run the audit (`stored == recomputed`) and fail readiness if inconsistent. Cross-service: Incident & Recovery runs R1-R5 (§7). Reconciliation **only repairs via owner APIs**.

## 3. Charging session lifecycle (authoritative: Charging Session Service)

```mermaid
stateDiagram-v2
  [*] --> REQUESTED: POST /sessions
  REQUESTED --> RESERVED: allocation.created
  REQUESTED --> WAITING: allocation.rejected (retryable)
  REQUESTED --> FAILED: allocation.rejected (final)
  WAITING --> RESERVED: allocation.created
  WAITING --> FAILED: rejected final / departure passed / attempts exhausted
  RESERVED --> CHARGING: reservation confirmed
  RESERVED --> WAITING: confirm failed (expired/released) or grid.reservation.released
  CHARGING --> PAUSED: station.offline / charger.faulted / pause API
  CHARGING --> COMPLETED: target reached (meter.progress.updated)
  CHARGING --> WAITING: released(REVOKED_CAPACITY)
  CHARGING --> FAILED: unrecoverable
  PAUSED --> CHARGING: resume (reservation still CONFIRMED & charger usable)
  PAUSED --> WAITING: reservation revoked or pause grace exceeded
  PAUSED --> FAILED: pause timeout
  REQUESTED --> CANCELLED: cancel
  WAITING --> CANCELLED: cancel
  RESERVED --> CANCELLED: cancel
  CHARGING --> CANCELLED: cancel / vehicle disconnected
  PAUSED --> CANCELLED: cancel / vehicle disconnected
  COMPLETED --> [*]
  FAILED --> [*]
  CANCELLED --> [*]
```

### 3.1 Authority per state
All states are owned by the Charging Session Service: no other service writes `status`. Others *influence* it only by events: Allocation (`allocation.*`), Grid (`grid.reservation.*`), Station (`station.offline`, `charger.faulted`), Metering (`meter.progress.updated`). Grid owns the *reservation* state, Station the *claim* state, independent of session state.

### 3.2 Transition table (complete; anything not listed is **forbidden** -> `409 INVALID_STATE_TRANSITION` for API calls, ignored+logged for stale events)

| From | To | Trigger | Side effects (same TX unless noted) |
|---|---|---|---|
| (none) | REQUESTED | `POST /sessions` | outbox `charging.requested` |
| REQUESTED | RESERVED | `allocation.created` (matching `attempt`) | store charger/feeder/reservation/kW/energy; then confirm (async step, S4) |
| REQUESTED, WAITING | WAITING | `allocation.rejected` retryable | `status_reason` |
| REQUESTED, WAITING | FAILED | `allocation.rejected` final / `departure_at` passed (scheduler) | outbox `charging.failed` |
| WAITING | RESERVED | `allocation.created` | as above |
| RESERVED | CHARGING | confirm returns 200 | set `started_at`; outbox `charging.started` |
| RESERVED | WAITING | confirm 409 / `released(EXPIRED or REVOKED_CAPACITY)` for this reservation; `attempt+1`; outbox `charging.requested` | clears reservation fields |
| CHARGING | PAUSED | `station.offline`, `charger.faulted` (for its station/charger); `POST /pause` | outbox `charging.paused`; reservation **retained** (pause grace default 120 s) |
| CHARGING, PAUSED | WAITING | `released(REVOKED_CAPACITY)` for its reservation | `attempt+1`, outbox `charging.requested`; claim freed by Allocation |
| PAUSED | WAITING | pause grace (120 s) elapsed without recovery | `attempt+1`, outbox `charging.requested`; Allocation aborts the old allocation |
| PAUSED | CHARGING | `POST /resume` or `station.online`/`charger.recovered` while reservation CONFIRMED | outbox `charging.resumed` |
| PAUSED | FAILED | pause grace + `pause-timeout` exceeded | outbox `charging.failed(PAUSE_TIMEOUT)` |
| CHARGING | COMPLETED | `meter.progress.updated` with `deliveredEnergyKwh >= energyRequestedKwh` or `socPercent >= target` | outbox `charging.completed` |
| CHARGING | FAILED | unrecoverable (e.g. `STATION_FAILURE` after pause timeout, `INTERNAL`) | outbox `charging.failed` |
| any non-terminal | CANCELLED | `POST /cancel` (user/operator/reconciliation/vehicle disconnect) | outbox `charging.cancelled` |
| COMPLETED, FAILED, CANCELLED | anything | - | **forbidden** (terminal) |

Explicitly forbidden examples: REQUESTED -> CHARGING, WAITING -> CHARGING, RESERVED -> PAUSED, CHARGING -> RESERVED/REQUESTED, COMPLETED -> *, CANCELLED -> *.

### 3.3 Event-specific behaviour (what happens when ...)
- **Session completes:** `charging.completed` -> Grid releases reservation (`SESSION_ENDED`), Station releases claim, Allocation drops queue entry, Metering finalizes.
- **Vehicle disconnects:** simulator calls `POST /sessions/{id}/cancel {reason: VEHICLE_DISCONNECTED}` -> same cleanup as above.
- **Station fails:** `station.offline` -> every CHARGING session of that station -> PAUSED (reservation retained). If the station returns within the pause grace period (default 120 s) the session resumes. Otherwise the session moves PAUSED -> WAITING and publishes `charging.requested` with `attempt+1`. **Allocation is the single owner of cleanup:** on seeing a higher attempt for a session it already holds an allocation for, it first aborts the old one (releases the old reservation with `ALLOCATION_ABORTED` and the old claim) and only then allocates anew. If re-allocation keeps failing, the session ends FAILED after `pause-timeout` (default 600 s since pausing).
- **Grid reduces power:** `grid.reservation.adjusted` -> Session updates `allocated_power_kw` (no state change); `released(REVOKED_CAPACITY)` -> CHARGING/PAUSED -> WAITING and re-request.

### 3.4 Guards against stale and duplicate events
Every event handler first loads the session and checks `(currentStatus, attempt, reservationId)` against the event; an event that no longer applies (e.g. `allocation.created` for attempt 1 when the session is at attempt 2, or `released` for an old reservation) is acknowledged and ignored with a log + counter `gridpulse_events_ignored_total{reason="stale"}`. Because Kafka orders only per key, and `sessionId` is the key of both `session.events` and `allocation.events` but **not** of `grid.events`, Session must never assume grid events arrive in order relative to allocation events.

## 4. Consistency model per concern

| Concern | Model | Mechanism | Staleness bound / recovery |
|---|---|---|---|
| Grid capacity & reservations | **Strong** (linearizable per feeder) | PG tx + row lock | none; audited |
| Charging session status | Strong within Session; eventual w.r.t. others | PG tx + optimistic version | events lag normally < 1 s; reconcile R2/R5 |
| Charger claims | Strong (per charger) | partial unique index | HELD TTL 60 s |
| Station availability | Eventual for readers (Allocation read model), strong for claims | events + authoritative claim call | claim is the truth; a stale read model only causes a rejected claim and a retry |
| Meter readings | Eventual, idempotent, at-least-once, per-session ordered | Kafka + unique (session, seq) | gaps recorded, not repaired (telemetry is lossy by nature); energy totals are cumulative so they self-heal |
| Incident state | Strong within Incident; derived from events | PG tx + unique open-per-subject index | auto-resolve on recovery events |
| Cross-service workflows | Eventual with compensation (saga-like, **choreography + 3 sync calls**) | idempotency, TTLs, reconciliation | bounded by TTLs (30/60 s) + reconciliation interval (60 s) |

## 5. Idempotency rules (summary)

| Where | Key | Behaviour on duplicate |
|---|---|---|
| `POST /sessions`, `/vehicles`, `/stations`, `/feeders` | `Idempotency-Key` header | same response (replay) |
| `POST /reservations` | `requestId` | same reservation |
| `POST /chargers/{id}/claims` | `(chargerId, sessionId)` | same claim |
| confirm / release / claim-release | resource state | no-op success |
| Kafka consumers | `(consumer, eventId)` in `processed_events` | skip |
| Telemetry | `(sessionId, seq)` | `ON CONFLICT DO NOTHING` |
| Outbox relay | `eventId` | duplicates possible on relay crash; consumers dedupe |

## 6. Transactional outbox

Decision [ADR-0007](../decisions/0007-transactional-outbox-polling.md): **polling publisher**, not CDC.

- Table `outbox_events` in the same DB as the business tables; the service inserts rows in the *same transaction* as its state change - this removes the dual-write problem (state committed but event lost, or the reverse).
- Relay: scheduled task (every 100-200 ms) selects the oldest unpublished rows `ORDER BY id LIMIT 100 FOR UPDATE SKIP LOCKED`, sends to Kafka (`acks=all`, idempotent producer), waits for acks, then sets `published_at`. Multiple instances are safe (SKIP LOCKED) but per-key ordering requires that rows of the same key are published in `id` order: the relay sends a batch sequentially per key and stops a key's batch at the first failure.
- Guarantee: **at-least-once, ordered per key**. A crash between Kafka ack and `published_at` update republishes the row -> duplicates are expected and handled by consumers.
- Failure recovery: relay is stateless; backlog drains on restart. Metric `gridpulse_outbox_pending` (alert if > threshold or oldest age > 30 s).
- Debezium/CDC was rejected for the MVP (extra moving parts: Kafka Connect, replication slots). Implementation lives in `libs/gridpulse-platform` (messaging package, P2-03); each service owns its own table.
- Not every write needs an outbox: raw telemetry (produced by the simulator) and Metering's own readings do not.

## 7. Reconciliation (Incident & Recovery Service)

Runs every 60 s (config) and on demand; one run at a time (advisory lock in `incident_db`). Reads via public list endpoints, repairs via public mutating endpoints. All repairs are idempotent. A repair is only attempted if the inconsistency is observed in **two consecutive runs** (grace for in-flight events), except R4.

| ID | Check | Detection | Repair (owner API) |
|---|---|---|---|
| R1 | Orphan reservation: active reservation whose session is terminal or unknown | Grid `GET /reservations?status=CONFIRMED` x Session `GET /sessions/{id}` | `DELETE /reservations/{id}?reason=MANUAL_RECONCILIATION` |
| R2 | Session RESERVED/CHARGING/PAUSED whose reservation is RELEASED/missing | Session list x Grid `GET /reservations?sessionId=` | `POST /sessions/{id}/cancel {reason: RECONCILIATION}` (client then re-requests) |
| R3 | Orphan claim: active claim whose session is terminal/unknown | Station `GET /claims?status=CONFIRMED` x Session | `DELETE /chargers/{id}/claims/{sessionId}` |
| R4 | Feeder audit mismatch | Grid `GET /feeders/{id}/audit` | none automatic: raise CRITICAL incident (P0 bug) |
| R5 | Stuck session: non-terminal with no state change for > N min (RESERVED > 2 min, WAITING past departure) | Session list | cancel (RECONCILIATION) + incident `SESSION_STUCK` |

Findings are stored (`reconciliation_findings`) and exposed for the consistency experiment.

## 8. What is deliberately not guaranteed
- Exactly-once processing end to end (we provide at-least-once + idempotency).
- Cross-service snapshots (a dashboard may briefly show a reservation without its session).
- No loss of *telemetry* readings (best-effort stream; accepted commands and requests are not lost, telemetry may be).
