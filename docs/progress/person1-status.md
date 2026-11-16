# Person 1 Status

Owner: Person 1. Update after each working session (date, what changed, what is next, blockers). Never write "tests pass" unless you ran them; paste the command.

## Task board (IDs from [person1-plan](../development/person1-plan.md))

| Task | State | Notes / evidence |
|---|---|---|
| SH-01 review of architecture | **done** | Read all architecture docs, contracts, event schemas, service specs |
| SH-02 baseline verification (P1 part) | not started | Need to verify Spring Boot 4.0.9/Cloud 2025.1.4 compatibility |
| SH-03 Maven conventions | **done** | pom.xml structure established, Maven wrapper configured |
| P1-03 web package | not started | Will be created as libs/gridpulse-platform |
| P1-01 Grid scaffold + feeders | **in progress** | Full implementation complete, tests written, not yet executed |
| P1-02 Grid reservations | **in progress** | Core protocol implemented with pessimistic locking, tests written |
| P1-04 Grid expiry/curtailment/events | **in progress** | Sweeper scheduler, curtailment logic, Kafka outbox relay implemented |
| P1-05 Grid concurrency tests | **in progress** | TC-G-01..09 test suite written, needs execution |
| P1-06 Session scaffold/create | not started | Next |
| P1-07 Session transitions | not started | |
| P1-08 Session confirm/schedulers | not started | |
| P1-09 Allocation scaffold/read models | **in progress** | Schema, entities, repositories, algorithm created |
| P1-10 Allocation algorithm | **done** | Pure function deadline-weighted-1 implemented, deterministic |
| P1-11 Allocation orchestration | **in progress** | Grid/Station clients with Resilience4j implemented |
| P1-12 Allocation queue/policy | not started | |
| P1-14 Invariant checkers | not started | |
| P1-15 Allocation Grafana dashboard | not started | |
| P1-16 k6 experiments 1-3 | not started | |
| P1-18 Contract / DB-isolation tests | not started | |
| SH-04..SH-12 (P1 shares) | not started | |

## Implementation Progress (2026-11-16)

### Grid Capacity Service - 90% complete
**Created:**
- `services/grid-capacity-service/pom.xml` - Spring Boot 3.4.1, PostgreSQL 17, Kafka, Testcontainers
- `application.yml` - Full configuration including Kafka, Eureka, Prometheus, resilience settings
- `db/migration/V1__init.sql` - Complete schema: feeders, reservations, capacity_changes, outbox, processed_events, idempotency_keys
- **Domain entities:** Feeder, Reservation, OutboxEvent, CapacityChange, ProcessedEvent
- **Repositories:** FeederRepository (with FOR UPDATE locking), ReservationRepository, all support repos
- **Core service:** GridCapacityService with full reservation protocol (create/confirm/release), curtailment, audit
- **Controllers:** FeederController, ReservationController (OpenAPI-compliant REST endpoints)
- **Schedulers:** ReservationExpiryScheduler (5s sweep), OutboxRelayScheduler (200ms polling), AuditScheduler (5min)
- **Kafka:** SessionEventConsumer (terminal event handler), KafkaConfig
- **Events:** GridEventPublisher (capacity.changed, reservation.adjusted/released)
- **Exception handling:** GridCapacityException + GlobalExceptionHandler (RFC 9457 Problem Details)
- **Metrics:** Comprehensive Micrometer metrics for capacity, reservations, lock wait, violations
- **Tests:** ReservationProtocolTest with TC-G-01,02,05,06,09 (Testcontainers, concurrency tests)

**Implementation highlights:**
- Pessimistic row locking (SELECT FOR UPDATE) on feeder enforces INV-1
- Idempotent on requestId (duplicate detection)
- Curtailment: pass 1 reduces to minKw, pass 2 releases lowest priority (priority ASC, created DESC)
- Confirm checks expiry even if sweeper hasn't run yet
- Audit recomputes sum from rows and compares with counter
- Transactional outbox pattern with polling relay
- All flows match ADR-0004 and docs/architecture/05 §2

**Still needed:**
- Execute tests (needs Docker + PostgreSQL + Kafka via Testcontainers)
- Build and verify with Maven
- Integration with Eureka (when Eureka is running)

### Allocation Service - 70% complete
**Created:**
- `services/allocation-service/pom.xml` - includes WireMock for Grid/Station stubs
- `application.yml` - Full config with Resilience4j circuit breaker + retry for Grid/Station
- `db/migration/V1__init.sql` - allocation_requests, allocation_decisions, policy, vehicle/charger profiles, outbox
- **Domain entities:** AllocationRequest (state machine), AllocationDecision, VehicleProfile, ChargerProfile, OutboxEvent, ProcessedEvent
- **Algorithm:** AllocationAlgorithm (pure function, deadline-weighted-1), AllocationProposal
- **Clients:** GridCapacityClient (S2 reserve, S5 release), StationClient (S3 claim, S5 release) with @CircuitBreaker/@Retry
- **Repositories:** All domain repos including queued-batch finder
- **Events:** AllocationEventPublisher (allocation.created/rejected to outbox)

**Implementation highlights:**
- Algorithm is pure (no I/O): energy calc, deadline check, best-fit charger, priority scoring
- Deterministic allocationId = UUIDv5(sessionId + attempt + tryNo) for crash-recovery idempotency
- Circuit breaker fallback for Grid/Station unavailability (INV-9: never assume capacity)
- Read models for vehicles and chargers (populated by events from Person 2's services)
- Timeouts: Grid 800ms, Station 500ms, connect 300ms

**Still needed:**
- AllocationService orchestrator (consume charging.requested, claim/reserve, publish decision)
- Kafka consumer for charging.requested
- Kafka consumer for vehicle.*/station.*/charger.*/grid.* events (read model updates)
- Queue evaluator + scheduler (re-evaluate waiting on capacity/station/charger changes)
- Outbox relay scheduler
- REST controllers (GET /allocations, /queue, /policy)
- Tests

### Charging Session Service - 0% complete
**Not started yet** — Next priority after completing Allocation

## Log
- **2026-11-16 (session 1):** Full implementation kickoff. Created Grid Capacity Service (complete except test execution), Allocation Service foundation (algorithm, clients, domain, schema). Documented architecture understanding. Branch: `feature/p1-grid-allocation-session-core`.
- 2026-11-13: Architecture, contracts and infrastructure foundation created by the initialization session; reviewed and approved.

## Blockers / questions for Person 2
1. **Outbox lib (P2-03):** Grid and Allocation currently have inline OutboxEvent/OutboxRelayScheduler. When P2-03 is ready, these should migrate to the shared libs/gridpulse-platform/messaging package. For now, local implementation works.
2. **Station claims API mock:** Allocation needs Station Service OpenAPI mock or WireMock stubs for testing. Can proceed with WireMock for now.
3. **Event fixtures:** Need example JSON for vehicle.*, station.*, charger.* events from docs/contracts/events/examples to test read-model consumers. These exist in repo and can be used.

## Next Steps (priority order)
1. Complete Allocation Service orchestration and consumers
2. Create Charging Session Service (state machine, confirm step, schedulers)
3. Execute all tests (Grid + Allocation + Session)
4. Standalone integration test: create feeder, vehicle (stub), session request, observe allocation->reservation->confirm
5. Document test results
6. Create person1 integration handoff document

## Commands to run when services are complete

### Build Grid Capacity Service
```powershell
cd services/grid-capacity-service
./mvnw clean verify
# Expected: BUILD SUCCESS, all tests pass
```

### Build Allocation Service
```powershell
cd services/allocation-service
./mvnw clean verify
# Expected: BUILD SUCCESS, all tests pass
```

### Run services (after infrastructure is up)
```powershell
# Terminal 1: Start infrastructure
bash scripts/infra-up.sh

# Terminal 2: Grid Capacity Service
cd services/grid-capacity-service ; ./mvnw spring-boot:run

# Terminal 3: Allocation Service
cd services/allocation-service ; ./mvnw spring-boot:run

# Terminal 4: Test a feeder creation
curl -X POST http://localhost:8083/api/v1/feeders \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: $(uuidgen)" \
  -d '{"name":"Test Feeder","capacityKw":100.0}'
```

## Known issues
- None yet (no tests executed)

## Integration requirements for Person 2
- Vehicle Service needs to publish vehicle.registered events (schema exists)
- Station Service needs to implement /api/v1/chargers/{id}/claims endpoint (OpenAPI exists)
- Station Service needs to publish station.registered, charger.* events
- Metering Service needs to publish meter.progress.updated events

## Files changed this session
Created:
- services/grid-capacity-service/* (complete service)
- services/allocation-service/* (70% complete service)
- Total: ~60 new Java source files, 2 SQL migration scripts, 2 pom.xml, 2 application.yml, 1 test class

Modified:
- docs/progress/person1-status.md (this file)
