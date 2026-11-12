# Allocation Service

| | |
|---|---|
| Owner | **Person 1** (reviewer: Person 2) |
| Port / DB | 8084 / `allocation_db` (role `gp_allocation`) |
| Contract | [OpenAPI](../contracts/openapi/allocation-service.yaml) |
| Directory | `services/allocation-service/` |

## 1. Purpose
Turns a charging request into a **power allocation proposal** and drives the reserve-then-claim protocol. It *proposes*; Grid Capacity *commits*.

## 2. Responsibilities
Consume `charging.requested`; maintain read models (vehicles, stations/chargers); pick candidate chargers; compute `requestedKw`/`minKw`/priority; claim charger (Station), reserve capacity (Grid); persist decisions; publish `allocation.created|rejected`; keep a **waiting queue** and re-evaluate it on capacity increase, reservation release, station/charger recovery and a periodic tick; abort stale allocations (attempt increase, terminal session).

## 3. Non-responsibilities
Committing capacity; session state; telemetry; deciding charger health (read model only; the claim is authoritative).

## 4. Why independent / monolith note
Independent: CPU-bound, replaceable algorithm versions (`algorithmVersion`), separate scaling; failure leaves committed charging untouched. A monolith would fold it into Session; the first merge candidate if the team falls behind ([02 §5](../architecture/02-service-boundaries.md)).

## 5. Algorithm (version `deadline-weighted-1`)
Inputs: vehicle (battery, max kW, priority class) from read model; request (initial/target SoC, departure); chargers on candidate stations; policy weights.
1. `energyKwh = (target - initial)/100 x battery`.
2. `hoursLeft = (departureAt - now)`; reject `DEADLINE_PASSED` if <= 0.
3. `requiredKw = energyKwh / hoursLeft` (average power that just meets the deadline). `DEADLINE_INFEASIBLE` (final) if `requiredKw > min(vehicleMaxKw, bestChargerKw)`.
4. `requestedKw = min(vehicleMaxKw, chargerMaxKw, max(requiredKw x 1.2, policy.minChargePowerKw))` (20 % margin), `minKw = max(policy.minChargePowerKw, min(requiredKw, requestedKw))`.
5. Priority for Grid: class base (30/60/90) + up to +10 urgency bonus = `10 x clamp(requiredKw/requestedKw)`.
6. Queue score (who is evaluated first when capacity frees): `urgencyWeight x urgency + priorityClassWeight x class + waitTimeWeight x waitMinutes` (descending; FCFS algorithm = wait time only).
7. Charger choice: filter by connector compatibility and read-model status AVAILABLE; if request names a station, restrict to it; prefer the charger with the smallest `maxPower >= requestedKw` (best fit), then most headroom on its feeder (cached `grid.capacity.changed` figures). Try up to 3 candidates on claim conflict.

Output kW has max 3 decimals. The algorithm is a **pure function** (no I/O) so it is exhaustively unit-testable and benchmarkable.

## 6. Orchestration (per request, one worker; see [05 §2.5](../architecture/05-consistency-and-transactions.md))
dedupe event -> upsert `allocation_requests` -> run algorithm -> `claim` (S3) -> `reserve` (S2) -> TX {decision, state ALLOCATED, outbox `allocation.created`} . Any rejection: release the claim (best effort S5) and TX {decision REJECTED_*, outbox `allocation.rejected`, state WAITING or ABORTED}. Final rejections (`VEHICLE_UNKNOWN` after N retries, `DEADLINE_*`) are `retryable=false`.

## 7. Data - [04 §2.3](../architecture/04-data-architecture.md)
`allocation_requests`, `allocation_decisions` (unique `(session_id, attempt)`... tries recorded with `tryNo`), `allocation_policy`, read models `vehicle_profiles`, `charger_profiles`, `outbox_events`, `processed_events`.

## 8. REST
`GET /allocations`, `GET /allocations/{id}`, `GET /allocations/queue`, `GET/PUT /policy`.

## 9. Events
| Publishes (`gridpulse.allocation.events.v1`, key `sessionId`) | Consumes |
|---|---|
| `allocation.created`, `allocation.rejected` | `charging.requested`, `charging.completed|failed|cancelled` (session topic); `vehicle.registered|updated`; `station.registered|offline|online`, `charger.faulted|recovered`; `grid.capacity.changed`, `grid.reservation.released` |

## 10. Dependencies
Sync: Grid (`reservations`), Station (`claims`) - each with breaker, timeout, bulkhead ([06](../architecture/06-resilience-and-recovery.md)). Async: as above.

## 11. Failure scenarios and recovery
| Scenario | Behaviour |
|---|---|
| Grid/Station down or breaker open | retryable reject (`GRID_UNAVAILABLE`/`STATION_UNAVAILABLE`), claim released; queue re-tries on tick with backoff |
| Crash between steps | redelivery + deterministic ids (idempotent), TTLs bound leaks ([05 §2.5](../architecture/05-consistency-and-transactions.md)) |
| Read model stale (charger dead, not yet known) | claim returns 409 -> next candidate |
| Duplicate `charging.requested` | dedupe by event id; per-`(session, attempt)` unique |
| Higher attempt for a session with an old allocation | abort old: release old reservation `ALLOCATION_ABORTED` + claim, then allocate |
| Poison message | 3 retries -> DLQ |
| Queue stampede after capacity increase | evaluate in score order, bounded batch per tick (config) to avoid thundering herd on Grid |

## 12. Idempotency / Security / Metrics / Health
Idempotency: event ids + deterministic `requestId`. Security: none in MVP. Metrics: `gridpulse_allocations_total{outcome,reason}`, `_queue_size`, `_duration_seconds`, breaker/bulkhead, lag. Health: readiness = DB + Kafka; dependencies are **not** part of readiness (a down Grid must not make Allocation un-ready; it degrades by rejecting).

## 13. Tests
**Unit:** algorithm table tests (energy, deadline, infeasible, margin, priority, queue ordering, best-fit charger); state transitions of `allocation_requests`; id derivation determinism.
**Integration:** Testcontainers (PG, Kafka) + WireMock for Grid/Station: happy path; partial grant; no capacity -> queued -> capacity increase -> allocated; Grid timeout then success on retry with same `requestId`; claim conflict then second candidate; breaker open fail-fast; duplicate event; attempt increase aborts old; read-model rebuild by replay. **Cross-service** (with real Grid): 500 concurrent requests never exceed feeder capacity (shared with Grid TC-G-01 at system level).

## 14. Definition of Done
Algorithm pure + >= 90 % branch coverage of it; all flows above tested; contract tests against the OpenAPI of Grid/Station stubs; metrics + dashboard; pause/abort cleanup verified; docs/status updated.
