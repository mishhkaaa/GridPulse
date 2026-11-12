# Vehicle Service

| | |
|---|---|
| Owner | **Person 2** (reviewer: Person 1) |
| Port / DB | 8081 / `vehicle_db` (role `gp_vehicle`) |
| Contract | [OpenAPI](../contracts/openapi/vehicle-service.yaml) |
| Directory | `services/vehicle-service/` |

## 1. Purpose
Reference data for electric vehicles (battery capacity, maximum charge power, connector, priority class). The thinnest service; deliberately the **first one Person 2 builds**, as the template for conventions (Flyway, outbox, error handler, metrics, tests, Eureka) that the other services copy.

## 2. Responsibilities
Register/read/update vehicles with validation and optimistic locking; publish `vehicle.registered` and `vehicle.updated` (full snapshot + `version`) via outbox.

## 3. Non-responsibilities
Per-session SoC, session state, ownership/users/billing, deletion workflows (not needed).

## 4. Independence / monolith note
Honest answer: a monolith would host this as one table. It is separate to keep reference data outside the transactional trio, to give Allocation a read-model source that survives Vehicle downtime, and as the low-risk first producer. Can be merged into Station by ADR without contract changes.

## 5. Data
`vehicles` (unique `registration_number`), `outbox_events`, `idempotency_keys`. No `processed_events` (consumes nothing).

## 6. REST
`POST/GET /vehicles`, `GET/PUT /vehicles/{id}`.

## 7. Events
Publishes `vehicle.registered`, `vehicle.updated` on `gridpulse.vehicle.events.v1` (key `vehicleId`). Consumes nothing.

## 8. Dependencies
PostgreSQL, Kafka (producer).

## 9. Failure scenarios and recovery
| Scenario | Behaviour |
|---|---|
| Crash after commit | outbox relay publishes later |
| Kafka down | writes succeed (outbox grows) |
| Duplicate registration (same key) | replayed response; same `registrationNumber` with new key -> 409 |
| Concurrent update | optimistic lock -> 409 |
| Service down | Allocation continues with its read model; new vehicles become known after recovery |

## 10. Idempotency / Security
`Idempotency-Key` on POST; PUT guarded by `version`. Security: none in MVP; registration numbers are fictitious.

## 11. Metrics / Health
Standard HTTP/JVM/Hikari + `gridpulse_outbox_pending`, `gridpulse_vehicles_total`. Readiness: DB + Kafka.

## 12. Tests
**Unit:** validation bounds, mapper, version increment. **Integration:** CRUD against Testcontainers PG; event published and valid against `vehicle.*.v1.schema.json` (schema check in test); idempotent replay; 422 on key reuse; concurrent PUT conflict; outbox survives Kafka outage (Testcontainers Kafka stop/start).

## 13. Definition of Done
Contract conformance; event schema tests; reusable conventions documented in `services/vehicle-service/README.md` for P2-05..; CI job green; status updated.
