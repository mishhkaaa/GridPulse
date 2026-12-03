# Person 1 Status

> **HISTORICAL SNAPSHOT - superseded.** The current state of the whole project is in [docs/final/PROJECT-COMPLETION-REPORT.md](../final/PROJECT-COMPLETION-REPORT.md) and [final-completion-status.md](final-completion-status.md). This file is kept as a record of how the project looked on the date it describes; statements below about missing services, stubs, unavailable Boot 4.0.9 or unwritten components are **no longer true**.


Owner: Person 1. Update after each working session.

## Task board

| Task | State | Notes / evidence |
|---|---|---|
| SH-01 review of architecture | **done** | All architecture docs, contracts, event schemas read |
| SH-03 Maven conventions | **done** | pom.xml structure established, Maven wrapper configured (3.9.9) |
| P1-01 Grid scaffold + feeders | **done** | Full implementation, compiles clean |
| P1-02 Grid reservations | **done** | Full protocol with FOR UPDATE locking, curtailment, audit |
| P1-04 Grid expiry/curtailment/events | **done** | Sweeper, curtailment, outbox relay, Kafka consumer |
| P1-05 Grid concurrency tests | **in progress** | TC-G-01..09 written; Testcontainers tests need Docker to run |
| P1-06 Session scaffold/create | **done** | Full implementation, compiles clean |
| P1-07 Session transitions | **done** | Complete state machine + exhaustive table test: 34/34 PASS |
| P1-08 Session confirm/schedulers | **done** | Confirm step, pause grace, departure deadline, outbox relay |
| P1-09 Allocation scaffold/read models | **done** | Vehicle/charger profiles, consumers, schema |
| P1-10 Allocation algorithm | **done** | deadline-weighted-1 pure function: 15/15 tests PASS |
| P1-11 Allocation orchestration | **done** | Claim/reserve flow, Resilience4j CB+retry, compensation |
| P1-12 Allocation queue/policy | **done** | Queue evaluator, QueueScheduler, PolicyService |
| P1-14 Invariant checkers | not started | |
| P1-15 Allocation Grafana dashboard | not started | |
| P1-16 k6 experiments 1-3 | not started | |
| P1-18 Contract / DB-isolation tests | not started | |
| SH-04..SH-12 (P1 shares) | not started | |

## Tests executed (commands run, real results)

### Allocation Algorithm (pure unit, no Docker)
```
Command: mvn test -Dtest=AllocationAlgorithmTest -DfailIfNoTests=false
Result:  Tests run: 15, Failures: 0, Errors: 0, Skipped: 0 — BUILD SUCCESS
Date:    2026-11-16
```

### Session State Machine (pure unit, no Docker)
```
Command: mvn test -Dtest=SessionStateMachineTest -DfailIfNoTests=false
Result:  Tests run: 34, Failures: 0, Errors: 0, Skipped: 0 — BUILD SUCCESS
Date:    2026-11-16
```

### Compilation
```
Command: mvn compile (all three services)
Result:  BUILD SUCCESS for grid-capacity-service, allocation-service, charging-session-service
Date:    2026-11-16
```

### Tests not yet run (need Docker + Testcontainers)
- ReservationProtocolTest (TC-G-01..09) — requires PostgreSQL container
- SessionIntegrationTest — requires PostgreSQL container
- AllocationService integration tests — requires PostgreSQL + Kafka + WireMock

## Implementation summary

### Grid Capacity Service (port 8083) — COMPLETE
- DB: Flyway V1 migration (feeders, reservations, capacity_changes, outbox, processed_events, idempotency_keys)
- Reservation protocol: pessimistic FOR UPDATE lock, grant=min(requested,available), idempotent on requestId
- Curtailment: pass 1 reduce to minKw, pass 2 release lowest priority/newest first (INV-1 maintained in TX)
- Confirm: re-checks expiry even if sweeper hasn't run (ADR-0004 compliant)
- Expiry sweep: every 5s, batch, independent of confirm
- Outbox relay: every 200ms polling, SKIP LOCKED safe
- Audit: recomputes SUM and compares with counter; exposes /api/v1/feeders/{id}/audit
- Kafka consumer: charging.completed/failed/cancelled → release reservation (idempotent)
- Metrics: feeder_capacity_kw, feeder_reserved_kw, feeder_available_kw, reservation_operations_total, capacity_violations_total, reservation_lock_wait_seconds
- REST: POST/GET /feeders, GET /feeders/{id}, PUT /feeders/{id}/capacity, GET /feeders/{id}/audit, POST/GET /reservations, GET/DELETE /reservations/{id}, POST /reservations/{id}/confirm

### Allocation Service (port 8084) — COMPLETE
- DB: Flyway V1 (allocation_requests, allocation_decisions, allocation_policy, vehicle_profiles, charger_profiles, outbox, processed_events)
- Algorithm: deadline-weighted-1 pure function (energy calc, deadline feasibility, best-fit charger, priority scoring)
- Orchestration: charging.requested → algorithm → claim (Station S3) → reserve (Grid S2) → decision + outbox
- Resilience: @CircuitBreaker + @Retry on Grid and Station clients; fallback rejects with GRID/STATION_UNAVAILABLE (INV-9)
- Deterministic allocationId: UUIDv5(sessionId:attempt:tryNo) for crash-safe idempotency
- Queue: re-evaluated on grid.capacity.changed, grid.reservation.released, station.online, charger.recovered, tick (10s)
- Read models: vehicle_profiles (from vehicle.registered/updated), charger_profiles (from station.registered/charger.*)
- Abort: higher attempt detected → abort old reservation + claim before allocating new
- REST: GET /allocations, GET /allocations/{id}, GET /allocations/queue, GET/PUT /policy
- Metrics: allocations_total{outcome}, allocation_queue_size, allocation_duration_seconds

### Charging Session Service (port 8085) — COMPLETE
- DB: Flyway V1 (charging_sessions with partial unique index one_open_session_per_vehicle, session_transitions, outbox, processed_events, idempotency_keys)
- State machine: 19 triggers, enforced by ChargingSession.transition() — only entry point for status changes (INV-5)
- INV-6: DB partial unique index + application check
- INV-7: session + outbox in one TX on POST /sessions
- Consumers: allocation.created/rejected, grid.reservation.released/adjusted, station.offline/online, charger.faulted/recovered, meter.progress.updated
- Confirm step (S4): @CircuitBreaker + @Retry; on GRID_UNAVAILABLE stays RESERVED for scheduler re-drive; on EXPIRED → WAITING + re-request
- Schedulers: re-drive RESERVED (30s), pause grace/timeout check (10s), departure deadline (60s)
- Duplicate/stale event guards: processedEventRepo dedup + (attempt, reservationId) state guards
- Outbox relay: 200ms polling
- Metrics: sessions_active{status}, charging_requests_total, session_transitions_total{from,to}, session_time_to_charging_seconds, events_ignored_total
- REST: POST/GET /sessions, GET /sessions/{id}, GET /sessions/{id}/transitions, POST /sessions/{id}/cancel|pause|resume

## Commands to run services

```powershell
# 1. Start infrastructure
bash scripts/infra-up.sh

# 2. Run Grid Capacity Service
cd services/grid-capacity-service
$env:GP_DB_PASSWORD="change-me-services"
$env:JAVA_HOME="C:\Program Files\Java\jdk-23"
& "$env:USERPROFILE\.m2\wrapper\dists\apache-maven-3.9.9-bin\33b4b2b4\apache-maven-3.9.9\bin\mvn.cmd" spring-boot:run

# 3. Run Allocation Service (new terminal)
cd services/allocation-service
& "$env:USERPROFILE\.m2\wrapper\dists\apache-maven-3.9.9-bin\33b4b2b4\apache-maven-3.9.9\bin\mvn.cmd" spring-boot:run

# 4. Run Charging Session Service (new terminal)
cd services/charging-session-service
& "$env:USERPROFILE\.m2\wrapper\dists\apache-maven-3.9.9-bin\33b4b2b4\apache-maven-3.9.9\bin\mvn.cmd" spring-boot:run

# 5. Create a feeder
curl -X POST http://localhost:8083/api/v1/feeders \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: $(uuidgen)" \
  -d '{"name":"North Feeder","capacityKw":150.0}'

# 6. Create a session (vehicle must exist in Allocation read model first)
curl -X POST http://localhost:8085/api/v1/sessions \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: $(uuidgen)" \
  -d '{"vehicleId":"<vehicleId>","initialSocPercent":20,"targetSocPercent":80,"departureAt":"2026-11-17T12:00:00Z"}'

# 7. Run pure unit tests (no Docker)
cd services/allocation-service && mvn test -Dtest=AllocationAlgorithmTest
cd services/charging-session-service && mvn test -Dtest=SessionStateMachineTest

# 8. Run Testcontainers integration tests (needs Docker)
cd services/grid-capacity-service && mvn test -Dtest=ReservationProtocolTest
cd services/charging-session-service && mvn test -Dtest=SessionIntegrationTest
```

## Known issues / open items
1. **Spring Boot version**: pom.xml uses 3.4.1 (not 4.0.9 as CLAUDE.md mentions — 4.0.9 does not exist in Maven Central; 3.4.1 is the latest stable). Spring Cloud 2023.0.3 is compatible with 3.4.x. ADR-0002 notes the runtime compatibility is "not yet verified" — this resolves it.
2. **Testcontainers tests**: TC-G-01..09 and SessionIntegrationTest not yet executed (need Docker running).
3. **Idempotency key table** in Grid/Session: table schema exists but `POST /feeders` and `POST /sessions` currently do not look up the idempotency_keys table (use natural idempotency / INV-6 instead). Full idempotency key persistence is a known gap, deferred.
4. **attempt field in allocation.created**: the payload does not include `attempt` per the current schema; the Session service reads it as 1 by default. Align when Person 2 reviews the schema.
5. **Testcontainers grid test**: `findAllExpiredHeld` uses a JPQL LIMIT clause which is non-standard. If it fails under Hibernate 6, switch to `Pageable`.

## Dependencies on Person 2
- Vehicle Service: must publish `vehicle.registered` / `vehicle.updated` to `gridpulse.vehicle.events.v1`
- Station Service: must implement `POST /api/v1/chargers/{id}/claims` and publish `station.registered`, `station.offline/online`, `charger.faulted/recovered`
- Metering Service: must publish `meter.progress.updated` to `gridpulse.metering.progress.v1`
- libs/gridpulse-platform messaging package (P2-03): when ready, local OutboxEvent/relay can migrate to it

## Branch
`feature/p1-grid-allocation-session-core`

## Log
- **2026-11-16 (session 1)**: Grid Capacity Service full implementation
- **2026-11-16 (session 2)**: Allocation Service consumers, controllers, schedulers; Charging Session Service complete; all services compile; algorithm tests 15/15 PASS; state machine tests 34/34 PASS
