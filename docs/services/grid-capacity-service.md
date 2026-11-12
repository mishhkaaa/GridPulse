# Grid Capacity Service

| | |
|---|---|
| Owner | **Person 1** (reviewer: Person 2) |
| Port / DB | 8083 / `grid_db` (role `gp_grid`) |
| Contract | [OpenAPI](../contracts/openapi/grid-capacity-service.yaml); events in [event-catalog](../contracts/event-catalog.md) |
| Directory | `services/grid-capacity-service/` |

## 1. Purpose
The **single source of truth for how much power is committed on each feeder**. It guarantees INV-1/INV-2 ([05](../architecture/05-consistency-and-transactions.md)) under concurrency and failure by being the only writer of `feeders` and `reservations`.

## 2. Responsibilities
Feeder CRUD-lite and capacity changes; reservation create/confirm/release; HELD-expiry sweeper; curtailment on capacity reduction (§ 05-2.4); audit of counter vs rows; publishing `grid.*` events via outbox; consuming terminal session events to release reservations.

## 3. Non-responsibilities
Choosing which session deserves power (priority arrives as input), charger/station state, session state, computing proposals, physical load measurement (Metering).

## 4. Why independent / where a monolith is simpler
Independent: it is the correctness anchor, low volume, must be conservative and rarely redeployed; failure of other services must not corrupt it. A monolith would merge it with Allocation in one transaction (simpler, no reserve/confirm protocol) but would couple deployment and hide the very distributed-consistency problem the project studies.

## 5. Data (owned) - see [04 §2.1](../architecture/04-data-architecture.md)
Tables: `feeders`, `reservations`, `capacity_changes`, `outbox_events`, `processed_events`, `idempotency_keys`. Critical constraints: `CHECK (reserved_kw <= capacity_kw)`, unique `request_id`, partial unique one-active-reservation-per-session.

## 6. REST endpoints
`POST/GET /feeders`, `GET /feeders/{id}`, `PUT /feeders/{id}/capacity`, `GET /feeders/{id}/audit`, `POST/GET /reservations`, `GET/DELETE /reservations/{id}`, `POST /reservations/{id}/confirm`. Full detail, examples, codes: OpenAPI.

## 7. Events
| Publishes | Consumes (group `grid-capacity-service`, topic) |
|---|---|
| `grid.capacity.changed`, `grid.reservation.adjusted`, `grid.reservation.released` (topic `gridpulse.grid.events.v1`, key `feederId`) | `charging.completed`, `charging.failed`, `charging.cancelled` (`gridpulse.session.events.v1`) -> release reservation `SESSION_ENDED` if `reservationId` present and reservation not RELEASED |

## 8. Dependencies
None synchronous (calls nobody). Needs PostgreSQL and Kafka. Eureka registration.

## 9. Failure scenarios and recovery
| Scenario | Behaviour |
|---|---|
| Crash mid-transaction | PG rolls back; nothing partially applied |
| Crash after commit before event leaves | outbox relay publishes on restart |
| Duplicate `charging.completed` | `processed_events` + release is idempotent by state |
| Session event arrives for unknown reservation | ack + log (stale) |
| Capacity reduced below committed | curtailment in same TX; events afterwards |
| Counter/row mismatch detected by audit | readiness DOWN, CRITICAL incident, **no auto-fix** (P0 defect) |
| Feeder lock contention | latency rises (`reservation_lock_wait_seconds`); requests time out at caller -> `GRID_UNAVAILABLE`; capacity stays correct |
| DB down | readiness DOWN; callers get 503 |

## 10. Idempotency
Create by `requestId`; confirm/release idempotent by state; capacity change by `expectedVersion`; consumers by `eventId`.

## 11. Security
None in MVP; capacity-change and delete endpoints are admin-type (open in MVP, [08](../architecture/08-security-and-assumptions.md)).

## 12. Metrics
`gridpulse_feeder_{capacity,reserved,available}_kw`, `gridpulse_capacity_violations_total`, `gridpulse_reservation_operations_total{op,result}`, `gridpulse_reservation_lock_wait_seconds`, outbox/DLQ/duplicate metrics, standard HTTP/JVM/Hikari.

## 13. Health
Liveness: JVM. Readiness: DB reachable, Kafka producer usable, last audit consistent.

## 14. Tests
**Unit (JUnit 5/Mockito):** grant arithmetic (`min(requested, available)`, `< minKw` rejection); curtailment ordering and pass 1/pass 2; expiry decision logic; clock injected.
**Integration (Testcontainers PostgreSQL + Kafka):**
| ID | Test |
|---|---|
| TC-G-01 | 200 threads x random requests on one feeder: `sum(HELD+CONFIRMED) <= capacity` always; audit consistent |
| TC-G-02 | same `requestId` 50x concurrently -> exactly one reservation |
| TC-G-03 | confirm vs expiry race (confirm at `expires_at +- 1 ms`): never CONFIRMED after expiry |
| TC-G-04 | capacity reduction concurrent with creates: invariant holds at every commit (sampled by a checker thread) |
| TC-G-05 | curtailment respects `minKw` then revokes lowest priority first |
| TC-G-06 | release idempotent; one `released` event only |
| TC-G-07 | replay of `requestId` after expiry returns RELEASED reservation |
| TC-G-08 | crash simulation: kill connection mid-TX -> no partial state; outbox relay delivers after restart |
| TC-G-09 | DB `CHECK` rejects a hand-written over-commit `UPDATE` (defence in depth) |

## 15. Definition of Done
OpenAPI conformance verified; all TC-G tests green in CI; metrics and dashboard panels present; audit endpoint and readiness wired; outbox + consumer idempotency tested; ADR-0004 assumptions confirmed or amended with measured lock-wait data; docs and [person1-status](../progress/person1-status.md) updated.
