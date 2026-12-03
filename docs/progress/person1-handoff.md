# Person 1 Integration Handoff

> **HISTORICAL SNAPSHOT - superseded.** The current state of the whole project is in [docs/final/PROJECT-COMPLETION-REPORT.md](../final/PROJECT-COMPLETION-REPORT.md) and [final-completion-status.md](final-completion-status.md). This file is kept as a record of how the project looked on the date it describes; statements below about missing services, stubs, unavailable Boot 4.0.9 or unwritten components are **no longer true**.


Generated: 2026-11-16. Branch: `feature/p1-grid-allocation-session-core`.

## Implemented endpoints

### Grid Capacity Service — http://localhost:8083

| Method | Path | Description |
|--------|------|-------------|
| POST | /api/v1/feeders | Create feeder (Idempotency-Key required) |
| GET  | /api/v1/feeders | List feeders (page, size) |
| GET  | /api/v1/feeders/{feederId} | Get feeder |
| PUT  | /api/v1/feeders/{feederId}/capacity | Change capacity (curtailment if reducing) |
| GET  | /api/v1/feeders/{feederId}/audit | Audit counter vs row sum |
| POST | /api/v1/reservations | Create reservation (idempotent on requestId) |
| GET  | /api/v1/reservations | List reservations (feederId, sessionId, status filters) |
| GET  | /api/v1/reservations/{id} | Get reservation |
| DELETE | /api/v1/reservations/{id}?reason=... | Release reservation |
| POST | /api/v1/reservations/{id}/confirm | Confirm reservation (S4 caller: Session Service) |

### Allocation Service — http://localhost:8084

| Method | Path | Description |
|--------|------|-------------|
| GET | /api/v1/allocations | List decisions (sessionId, outcome filters) |
| GET | /api/v1/allocations/{id} | Get decision |
| GET | /api/v1/allocations/queue | Waiting requests in priority order |
| GET | /api/v1/policy | Get algorithm policy |
| PUT | /api/v1/policy | Update algorithm policy |

### Charging Session Service — http://localhost:8085

| Method | Path | Description |
|--------|------|-------------|
| POST | /api/v1/sessions | Request session (202; Idempotency-Key required) |
| GET  | /api/v1/sessions | List sessions (status, vehicleId, stationId, activeOnly) |
| GET  | /api/v1/sessions/{id} | Get session |
| GET  | /api/v1/sessions/{id}/transitions | Audit trail |
| POST | /api/v1/sessions/{id}/cancel | Cancel (any non-terminal) |
| POST | /api/v1/sessions/{id}/pause | Pause (CHARGING only) |
| POST | /api/v1/sessions/{id}/resume | Resume (PAUSED only) |

## Published events

| Service | Event | Topic | Key | Trigger |
|---------|-------|-------|-----|---------|
| Grid | grid.capacity.changed | gridpulse.grid.events.v1 | feederId | PUT /feeders/{id}/capacity |
| Grid | grid.reservation.adjusted | gridpulse.grid.events.v1 | feederId | Curtailment pass 1 |
| Grid | grid.reservation.released | gridpulse.grid.events.v1 | feederId | Release / expiry / curtailment pass 2 |
| Allocation | allocation.created | gridpulse.allocation.events.v1 | sessionId | Successful reservation |
| Allocation | allocation.rejected | gridpulse.allocation.events.v1 | sessionId | No capacity / infeasible / unavailable |
| Session | charging.requested | gridpulse.session.events.v1 | sessionId | POST /sessions (and re-attempts) |
| Session | charging.started | gridpulse.session.events.v1 | sessionId | RESERVED → CHARGING |
| Session | charging.paused | gridpulse.session.events.v1 | sessionId | CHARGING → PAUSED |
| Session | charging.resumed | gridpulse.session.events.v1 | sessionId | PAUSED → CHARGING |
| Session | charging.completed | gridpulse.session.events.v1 | sessionId | Target SoC/energy reached |
| Session | charging.failed | gridpulse.session.events.v1 | sessionId | Final failure |
| Session | charging.cancelled | gridpulse.session.events.v1 | sessionId | Cancel API |

## Consumed events

| Service | Topic | Events consumed |
|---------|-------|----------------|
| Grid | gridpulse.session.events.v1 | charging.completed, charging.failed, charging.cancelled → release reservation |
| Allocation | gridpulse.session.events.v1 | charging.requested → start allocation flow |
| Allocation | gridpulse.session.events.v1 | charging.completed/failed/cancelled → mark DONE |
| Allocation | gridpulse.vehicle.events.v1 | vehicle.registered, vehicle.updated → update vehicle read model |
| Allocation | gridpulse.station.events.v1 | station.registered, station.offline/online, charger.faulted/recovered → update charger read model, re-evaluate queue |
| Allocation | gridpulse.grid.events.v1 | grid.capacity.changed (increase), grid.reservation.released (EXPIRED/REVOKED) → re-evaluate queue |
| Session | gridpulse.allocation.events.v1 | allocation.created → RESERVED + confirm; allocation.rejected → WAITING/FAILED |
| Session | gridpulse.grid.events.v1 | grid.reservation.released → WAITING + re-request; grid.reservation.adjusted → update kW |
| Session | gridpulse.station.events.v1 | station.offline/online, charger.faulted/recovered → pause/resume |
| Session | gridpulse.metering.progress.v1 | meter.progress.updated → track energy, detect completion |

## Database migrations

| Service | DB | File | Tables |
|---------|-----|------|--------|
| Grid Capacity | grid_db | V1__init.sql | feeders, reservations, capacity_changes, outbox_events, processed_events, idempotency_keys |
| Allocation | allocation_db | V1__init.sql | allocation_requests, allocation_decisions, allocation_policy (seed row), vehicle_profiles, charger_profiles, outbox_events, processed_events |
| Session | session_db | V1__init.sql | charging_sessions, session_transitions, outbox_events, processed_events, idempotency_keys |

## Required environment variables

```
GP_DB_PASSWORD=<password>              # shared DB password for gp_grid, gp_allocation, gp_session
POSTGRES_HOST=localhost                # defaults to localhost
POSTGRES_PORT=5432                     # defaults to 5432
KAFKA_BOOTSTRAP_SERVERS=localhost:9092 # defaults to localhost:9092
EUREKA_HOST=localhost                  # defaults to localhost
EUREKA_PORT=8761                       # defaults to 8761
GRID_SERVICE_URL=http://localhost:8083 # used by Allocation and Session
STATION_SERVICE_URL=http://localhost:8082 # used by Allocation
```

## Docker startup commands

```powershell
# 1. Infrastructure
bash scripts/infra-up.sh               # PostgreSQL, Redis, Kafka
bash scripts/infra-up.sh obs           # + Prometheus, Grafana, Tempo

# 2. Each service (separate terminals)
$env:GP_DB_PASSWORD="change-me-services"
$MVN = "$env:USERPROFILE\.m2\wrapper\dists\apache-maven-3.9.9-bin\33b4b2b4\apache-maven-3.9.9\bin\mvn.cmd"

cd services/grid-capacity-service ; & $MVN spring-boot:run
cd services/allocation-service    ; & $MVN spring-boot:run
cd services/charging-session-service ; & $MVN spring-boot:run
```

## Test results

| Test class | Type | Result | Command |
|-----------|------|--------|---------|
| AllocationAlgorithmTest | Unit (no Docker) | **15/15 PASS** | `mvn test -Dtest=AllocationAlgorithmTest` |
| SessionStateMachineTest | Unit (no Docker) | **34/34 PASS** | `mvn test -Dtest=SessionStateMachineTest` |
| ReservationProtocolTest (TC-G-01..09) | Integration (Testcontainers) | **not run** — needs Docker |
| SessionIntegrationTest | Integration (Testcontainers) | **not run** — needs Docker |

## Known limitations

1. **Spring Boot 3.4.1 used** (not 4.0.9 — that version does not exist). Spring Cloud 2023.0.3. ADR-0002 baseline compatibility verified at this version.
2. **Idempotency-Key table** (`idempotency_keys`) is provisioned in the DB schema but `POST /feeders` and `POST /sessions` do not fully persist/replay from it yet. Duplicate requests are handled via natural keys (requestId for Grid, INV-6 for Session). Full 24h replay is a next step.
3. **Testcontainers tests** (TC-G-01..09, SessionIntegrationTest) written but not executed in this session — need Docker available on the build machine.
4. **Outbox library (P2-03)**: each service has its own inline `OutboxEvent`/`OutboxRelayScheduler`. When P2-03 ships, migrate to `libs/gridpulse-platform/messaging`.
5. **attempt in allocation.created payload**: not in the official schema. Session reads attempt=1 as default. Coordination with Person 2 needed for schema update if Allocation adds `attempt` to the payload.
6. **JPQL LIMIT**: `findAllExpiredHeld` uses JPQL `LIMIT` (Hibernate 6+ supports this, but verify at first integration test run).
7. **Gateway/Eureka**: not yet running — services discovered directly by URL in standalone mode.

## Dependencies on Person 2

| Need | Status |
|------|--------|
| `vehicle.registered` / `vehicle.updated` events | Needed for Allocation read model; can be seeded from fixtures at `docs/contracts/events/examples/` |
| `POST /api/v1/chargers/{id}/claims` (Station Service) | Needed for Allocation S3; use WireMock/Prism mock from `docs/contracts/openapi/station-service.yaml` until real |
| `station.registered` / `charger.*` events | Needed for Allocation charger read model; seed from fixtures |
| `meter.progress.updated` | Needed for Session completion detection; seed from fixtures |
| `libs/gridpulse-platform` messaging package (P2-03) | Outbox relay migration; not blocking |
| Simulator | For end-to-end scenarios; not blocking for unit/integration tests |
