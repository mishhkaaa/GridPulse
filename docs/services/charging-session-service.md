# Charging Session Service

| | |
|---|---|
| Owner | **Person 1** (reviewer: Person 2) |
| Port / DB | 8085 / `session_db` (role `gp_session`) |
| Contract | [OpenAPI](../contracts/openapi/charging-session-service.yaml) |
| Directory | `services/charging-session-service/` |

## 1. Purpose
Authoritative owner of the **charging session lifecycle**. The state machine, transition table, stale-event guards and per-event behaviour are specified in [05 §3](../architecture/05-consistency-and-transactions.md) and are the contract for this service.

## 2. Responsibilities
Accept requests (`POST /sessions`, idempotent, 202); enforce one open session per vehicle; apply allocation/grid/station/meter events as transitions; perform the **confirm** step against Grid (S4) with retry and re-drive; schedule: re-drive `RESERVED`, pause grace, pause timeout, departure deadline; detect completion from `meter.progress.updated`; keep an append-only transition log; publish `charging.*` events.

## 3. Non-responsibilities
Computing allocations, holding capacity, storing readings, charger exclusivity.

## 4. Independence / monolith note
Independent because a session lives for hours and outlives any allocation attempt; it is the one place where state-machine correctness is verifiable. Could be a module of Allocation in a monolith.

## 5. Data - [04 §2.2](../architecture/04-data-architecture.md)
`charging_sessions` (unique open session per vehicle), `session_transitions`, `outbox_events`, `processed_events`, `idempotency_keys`.

## 6. REST
`POST/GET /sessions`, `GET /sessions/{id}`, `GET /sessions/{id}/transitions`, `POST /sessions/{id}/cancel|pause|resume`.

## 7. Events
| Publishes (`gridpulse.session.events.v1`, key `sessionId`) | Consumes (group `charging-session-service`) |
|---|---|
| `charging.requested|started|paused|resumed|completed|failed|cancelled` | `allocation.created|rejected`; `grid.reservation.adjusted|released`; `station.offline`, `charger.faulted`, `station.online`/`charger.recovered` (resume); `meter.progress.updated` |

## 8. Dependencies
Sync: Grid `confirm` only. No Vehicle call (Allocation validates the vehicle via its read model; unknown vehicle -> final rejection after retries).

## 9. Failure scenarios and recovery
| Scenario | Behaviour |
|---|---|
| Crash after `allocation.created` handled, before confirm | scheduler re-drives RESERVED sessions (confirm idempotent) |
| Confirm returns 409 expired/released | RESERVED -> WAITING, `attempt+1`, `charging.requested` |
| Grid down during confirm | stays RESERVED; retry until reservation TTL elapses, then WAITING |
| Stale/duplicate events | dedupe + `(status, attempt, reservationId)` guard; counter `events_ignored` |
| Optimistic-lock conflict (concurrent event + API call) | retry transition up to 3 times, re-evaluating guards |
| Meter progress stops | session remains CHARGING; Incident raises `TELEMETRY_SILENT`; operator/reconciliation R5 handles stuck sessions |
| Vehicle disconnect | `cancel(VEHICLE_DISCONNECTED)` from simulator |
| Kafka outage | accepted requests still 202 (outbox); events resume later |

## 10. Idempotency
`Idempotency-Key` on create; cancel on CANCELLED = 200; pause on PAUSED = 200; event dedupe by id; transitions guarded by version.

## 11. Security / Metrics / Health
Security: none in MVP. Metrics: `gridpulse_sessions_active{status}`, `_charging_requests_total`, `_session_transitions_total{from,to}`, `_session_time_to_charging_seconds`, `_events_ignored_total`. Health: readiness = DB + Kafka; Grid not included.

## 12. Tests
**Unit:** transition table exhaustive test (every (from, trigger) pair expected allowed/forbidden - generated from the table in 05 so doc and code cannot drift); guard logic; completion detection; scheduler decisions with injected clock.
**Integration (Testcontainers PG+Kafka, WireMock Grid):** create idempotency (same key 20x -> one session; different body -> 422); one-open-session-per-vehicle conflict; full happy path via injected events; confirm expiry path; pause/resume/grace/timeout; revoke path; duplicate and out-of-order events (allocation.created before charging.requested processed, stale attempts); crash re-drive; outbox atomicity (kill after commit).

## 13. Definition of Done
Exhaustive transition test green; INV-4..7 covered by tests; metrics; contract conformance; no state change outside the transition function (enforced by code structure + arch test); docs/status updated.
