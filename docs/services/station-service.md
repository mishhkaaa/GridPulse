# Station Service

| | |
|---|---|
| Owner | **Person 2** (reviewer: Person 1) |
| Port / DB | 8082 / `station_db` (role `gp_station`) + Redis |
| Contract | [OpenAPI](../contracts/openapi/station-service.yaml) |
| Directory | `services/station-service/` |

## 1. Purpose
Registry and health of charging stations/chargers, and **exclusive charger claims** so two sessions never share one physical charger (INV-3).

## 2. Responsibilities
Register stations with chargers (`station.registered`); liveness via heartbeats in Redis -> `station.offline|online`; operator/fault-injection endpoints (offline/online, charger fault/recover) -> events; claims (HELD with TTL -> CONFIRMED on `charging.started` -> RELEASED on terminal session events or TTL expiry); derive charger status; react to `incident.created|resolved` of type `TELEMETRY_SILENT` by faulting/recovering the charger.

## 3. Non-responsibilities
Power limits of the grid; choosing a charger; session state; storing telemetry.

## 4. Independence / monolith note
Independent: owns physical-asset truth and liveness, has a different change/failure profile (heartbeat traffic) from the transactional trio. In a monolith it would be a module sharing a DB with Vehicle.

## 5. Data - [04 §2.4](../architecture/04-data-architecture.md)
`stations`, `chargers`, `charger_claims` (two partial unique indexes), `outbox_events`, `processed_events`, `idempotency_keys`. Redis: ZSET `station:heartbeats`.

## 6. REST
Station: `POST/GET /stations`, `GET /stations/{id}`, `POST /stations/{id}/heartbeat|offline|online`. Charger: `GET /chargers/{id}`, `POST /chargers/{id}/fault|recover`. Claims: `POST /chargers/{id}/claims`, `DELETE /chargers/{id}/claims/{sessionId}`, `GET /claims`.

## 7. Events
| Publishes (`gridpulse.station.events.v1`, key `stationId`) | Consumes (group `station-service`) |
|---|---|
| `station.registered`, `station.offline`, `station.online`, `charger.faulted`, `charger.recovered` | `charging.started` (confirm claim), `charging.completed|failed|cancelled` (release claim), `incident.created|resolved` (only type `TELEMETRY_SILENT`) |

## 8. Dependencies
PostgreSQL, Redis (soft), Kafka. No outbound REST.

## 9. Failure scenarios and recovery
| Scenario | Behaviour |
|---|---|
| Heartbeat timeout (default 15 s wall) | scheduler (every 2 s) takes expired stations OFFLINE in a TX + outbox `station.offline(HEARTBEAT_TIMEOUT)`; returns ONLINE on next heartbeat unless reason MANUAL |
| Redis unavailable / flushed | detector pauses, grace window after restart; **no false offlines**; manual endpoints still work |
| Two claims race for a charger | partial unique index: one wins, other gets 409 `CHARGER_UNAVAILABLE` |
| Claim HELD never confirmed | expiry job releases after TTL (60 s) |
| Duplicate `charging.completed` | release idempotent |
| Service crash | state in PG; detector waits one full heartbeat timeout after process startup before evaluating stale scores, allowing heartbeats to resume ([ADR-0017](../decisions/0017-event-time-and-startup-grace.md)) |
| `station.offline` while claims exist | claims stay (sessions pause, reservation retained); released only by terminal events/abort |

## 10. Idempotency / Security
Station POST by `Idempotency-Key`; claim by `(charger, session)`; release no-op if absent; offline/online/fault/recover idempotent by state; consumers by `eventId`. Security: none in MVP.

## 11. Metrics / Health
`gridpulse_station_availability_ratio`, `gridpulse_chargers{status}`, `gridpulse_heartbeats_total`, `gridpulse_claims_total{result}`, outbox/lag. Readiness: DB + Kafka; Redis is a *soft* dependency (reported in health details, not failing readiness).

## 12. Tests
**Unit:** derived charger status truth table; heartbeat expiry selection (clock injected); claim state machine.
**Integration (Testcontainers PG, Redis, Kafka):** register -> event published; 100 concurrent claims on one charger -> exactly one wins; claim idempotency; TTL expiry; heartbeat timeout -> offline event -> heartbeat -> online; Redis flush -> no spurious offline; terminal event releases claim; `incident.created(TELEMETRY_SILENT)` -> `charger.faulted`; outbox atomicity.

## 13. Definition of Done
OpenAPI conformance; INV-3 test green; outbox + idempotent consumers; Redis loss test; metrics; readiness semantics; docs/status updated.
