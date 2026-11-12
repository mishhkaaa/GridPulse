# Person 1 Plan - Grid Intelligence and Resource Allocation

Owns: Grid Capacity, Allocation, Charging Session; PostgreSQL transactions and reservation logic; concurrency/consistency tests; allocation Grafana metrics. Shared tasks (SH-xx) are in [integration-plan](integration-plan.md) and summarized at the end.

**Legend.** Effort = focused working days (1 d ~ 6 h of real work), a *planning estimate, not a measurement*. Scope: **M** = MVP, **F** = full target, **S** = stretch (not counted). Type: **I** independent, **C** contract-dependent (can proceed against a mock/stub), **X** shared integration, **V** final validation. Capacity assumption and totals: [roadmap §2](roadmap.md).

## What Person 1 needs from Person 2 (and what removes the wait)

| Need | From | Contract that removes the dependency | Stub until real thing exists |
|---|---|---|---|
| Outbox relay + idempotent consumer helper | P2-03 | DDL in [04 §2.8](../architecture/04-data-architecture.md) + `EventPublisher`/`OutboxWriter` interface agreed in W1 | P1 writes outbox rows via a tiny local `OutboxWriter` and an in-memory publisher in tests; swaps to the library in P1-04 |
| Station claim API | P2-02 | [station-service.yaml](../contracts/openapi/station-service.yaml) | WireMock/Prism from the OpenAPI |
| `station.*`, `charger.*`, `vehicle.*` events | P2-01/02 | event schemas + examples | test fixtures from `docs/contracts/events/examples` published to Kafka by a script |
| `meter.progress.updated` | P2-06 | schema | fixtures |
| Simulator for end-to-end scenarios | P2-07..09 | scenario schema | curl/k6 scripts and fixtures |

## Tasks

### P1-01 Grid Capacity: scaffold, schema, feeders API - 2 d - M - I
- Prereq: SH-02, SH-03. Files: `services/grid-capacity-service/{pom.xml, src/main/java/..., src/main/resources/{application.yml, db/migration/V1__init.sql}}`.
- Contracts: `POST/GET /feeders`, `GET /feeders/{id}`; `idempotency_keys`.
- Acceptance: schema from [04 §2.1](../architecture/04-data-architecture.md) incl. CHECK + unique indexes; Eureka registration; `/actuator/health`; OpenAPI-conformant feeder endpoints.
- Tests: repository + controller tests with Testcontainers PG; CHECK constraint test (TC-G-09).
- Needs from P2: none.

### P1-02 Grid Capacity: reservation create/confirm/release - 2.5 d - M - I
- Prereq: P1-01. Contracts: `POST/GET/DELETE /reservations`, `POST .../confirm`; error codes `INSUFFICIENT_CAPACITY`, `RESERVATION_EXPIRED`, `RESERVATION_RELEASED`.
- Acceptance: algorithm exactly as [05 §2.2-2.3](../architecture/05-consistency-and-transactions.md); `requestId` idempotent; confirm re-checks expiry; DB clock for expiry.
- Tests: unit (grant arithmetic, confirm decision table); TC-G-02, TC-G-03, TC-G-06.
- Needs from P2: none.

### P1-03 `libs/gridpulse-platform` web package - 1.5 d - M - I
- Files: `libs/gridpulse-platform/src/.../web/{ProblemDetailsHandler, CorrelationIdFilter, IdempotencyKeySupport}`.
- Contracts: [error-handling](../contracts/error-handling.md).
- Acceptance: all codes in the catalogue; `X-Correlation-Id` in MDC and response; replay header; used by P1-01.
- Tests: MockMvc tests per code. Needs from P2: P2 reviews; P2 services adopt it from W2 (until then they use a copy of the interface).

### P1-04 Grid Capacity: expiry sweeper, curtailment, audit, events - 2.5 d - M - C
- Prereq: P1-02; P2-03 (outbox) or local `OutboxWriter`. Contracts: `PUT /feeders/{id}/capacity`, `GET /feeders/{id}/audit`; publishes `grid.*`; consumes `charging.completed|failed|cancelled`.
- Acceptance: [05 §2.3-2.4](../architecture/05-consistency-and-transactions.md); curtailment pass 1/2; events valid against schemas; readiness reflects audit.
- Tests: TC-G-04, TC-G-05, TC-G-07, TC-G-08; consumer idempotency; event schema validation.
- Needs from P2: P2-03 (stub: local OutboxWriter).

### P1-05 Grid concurrency and consistency test suite - 2 d - M - I
- Files: `services/grid-capacity-service/src/test/.../concurrency/*`. Acceptance: TC-G-01..09 green and stable (run 20x in CI loop once); documents measured lock-wait for the report. Tests: this is the test task.
- Needs from P2: none.

### P1-06 Session: scaffold, create API, outbox - 2 d - M - C
- Prereq: SH-02, SH-03, P1-03. Contracts: `POST/GET /sessions`, `GET /sessions/{id}`; publishes `charging.requested`.
- Acceptance: 202 + durable accept (session + outbox in one TX); idempotency; one open session per vehicle (409); validation (target > initial, departure in future).
- Tests: Testcontainers; kill-after-commit test; idempotency (20 parallel same key -> 1 row).
- Needs from P2: outbox lib (stub allowed).

### P1-07 Session: transition function and event handlers - 3 d - M - C
- Prereq: P1-06. Contracts: [05 §3](../architecture/05-consistency-and-transactions.md); consumes `allocation.*`, `grid.reservation.*`, `station.offline|online`, `charger.faulted|recovered`.
- Acceptance: one pure transition function driven by the table; stale/duplicate guards; `session_transitions` log; transitions endpoint.
- Tests: exhaustive table test generated from the doc table; duplicate/out-of-order event tests.
- Needs from P2: station events (fixtures).

### P1-08 Session: confirm step, schedulers, completion - 2 d - M - C
- Prereq: P1-07, P1-02. Contracts: Grid `confirm`; consumes `meter.progress.updated`; cancel/pause/resume endpoints.
- Acceptance: re-drive RESERVED; pause grace/timeout; departure deadline; completion on target reached; Resilience4j on confirm.
- Tests: injected clock scheduler tests; WireMock Grid (200/409/timeouts); crash re-drive test.
- Needs from P2: `meter.progress.updated` fixtures; real Metering at IC2.

### P1-09 Allocation: scaffold, read models, schema - 2 d - M - C
- Prereq: SH-02, SH-03, P1-03. Contracts: consumes `vehicle.*`, `station.registered|offline|online`, `charger.*`; read-only APIs.
- Acceptance: `vehicle_profiles`, `charger_profiles` kept current; rebuildable by replay; idempotent consumers.
- Tests: Testcontainers Kafka; replay-from-earliest test. Needs from P2: event fixtures.

### P1-10 Allocation: algorithm (pure) - 2 d - M - I
- Contract: [allocation-service §5](../services/allocation-service.md). Files: `.../algorithm/{AllocationAlgorithm, Proposal, QueueScore}`.
- Acceptance: deterministic, no I/O, versioned (`deadline-weighted-1`), FCFS variant for comparison.
- Tests: >= 90 % branch coverage; table tests (infeasible, margin, priority, best-fit charger). Needs from P2: none.

### P1-11 Allocation: orchestration and resilient clients - 3 d - M - C
- Prereq: P1-09, P1-10; P1-02 deployed or WireMock. Contracts: Grid `reservations`, Station `claims`; publishes `allocation.created|rejected`; deterministic ids.
- Acceptance: flow in [allocation-service §6](../services/allocation-service.md); timeouts/breaker/bulkhead per [06](../architecture/06-resilience-and-recovery.md); compensation; INV-9.
- Tests: WireMock failure matrix (timeout, 5xx, open circuit, claim conflict); crash-between-steps tests; duplicate event.
- Needs from P2: Station claims API (stub from OpenAPI until P2-02).

### P1-12 Allocation: waiting queue, retry triggers, abort, policy API - 2.5 d - M - C
- Acceptance: queue re-evaluation on `grid.capacity.changed`, `grid.reservation.released`, `station.online`, `charger.recovered` and tick; bounded batch; attempt-increase abort; `GET /allocations*`, `GET/PUT /policy`.
- Tests: queue ordering, stampede bound, abort cleanup. Needs from P2: none beyond P1-11.

### P1-14 Invariant checkers and cross-service consistency tests - 3.5 d - M - X/V
- Files: `tests/consistency/{checkers, scenarios}`. Checkers (usable against live system through public APIs): INV-1 (feeder audit + reservation sums), INV-2, INV-3, INV-5 (transition log validity), INV-6, reservation-vs-session agreement (R1/R2 oracle).
- Acceptance: 500 concurrent session requests across 2 feeders never violate INV-1..3; capacity-reduction scenario keeps INV-1; checkers reused by Experiments 1-6.
- Needs from P2: running Station + stubs; shared with P2-16 (P2 consumes the checker library).

### P1-15 Grafana: Allocation & Grid dashboard + metric review - 1 d - F - I
- Contract: [07 §5-6](../architecture/07-observability.md). Acceptance: panels listed in 07 render from real metrics; JSON committed.

### P1-16 k6 workloads and analysis for Experiments 1-3 - 2 d - M - C
- Files: `tests/performance/{load.js, spike.js, stress.js, lib/}`; [experiments docs](../experiments/load-testing.md). Acceptance: scripts reproduce documented workloads; results saved in the documented format; Grafana annotations.
- Needs from P2: simulator seeded data (topology); stations/vehicles seeded via script.

### P1-18 Cross-service contract and DB-isolation tests - 1.5 d - F - X
- Files: `tests/contract/*`. Acceptance: role isolation test (`gp_session` denied on `grid_db`), provider responses validated against OpenAPI for Grid/Allocation/Session, event examples published/consumed round-trip. Needs from P2: P2 services' endpoints (run per service as they land).

## Shared tasks led or co-owned by Person 1
SH-01 (0.5), SH-02 (1), SH-03 lead (1), SH-04 gateway + Eureka lead (2), SH-05 REST-side tracing (1), SH-06 Prometheus/Grafana + platform dashboard lead (1.5), SH-07 integration harness co-owner (2.5), SH-08 React dashboard lead (3), SH-09 (1), SH-10 CI lead (1), SH-11 integration checkpoints (3), SH-12 final docs/demo (1.5).

## Totals
See [roadmap §2](roadmap.md) (computed from this file and the Person 2 plan).

## Person 1 first-week checklist
1. SH-01: read all of `docs/architecture/05-*`, `docs/contracts/*`; raise objections as PR comments or ADR proposals.
2. SH-02 (Eureka/Gateway part), SH-03 (Maven conventions).
3. P1-03, then P1-01.
