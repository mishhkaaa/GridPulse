# Integration sprint 1: first real seven-service run

Date: 2026-11-18/19. Branch `main`, **all changes uncommitted** (sprint rule: no automatic commit/push/merge). No Person 1 stubs were used as evidence anywhere below.

Legend: **PASS** = executed, output seen. **FAIL** = executed, failed. **NOT RUN**. **STUB-ONLY** = only ever exercised against stubs.

## Verdict

| Completion criterion | Result |
|---|---|
| All 7 services compile and start | PASS (`./mvnw -DskipTests package` via `scripts/stack-up.sh --build --fast`; all seven `UP`) |
| DB connections work | PASS (all `/actuator/health` db components UP; verifier reads each DB) |
| Core workflow on real services | PASS: `real-flow-20261119T075745Z.json` (two sessions COMPLETED, concurrently on two chargers) |
| Kafka messages match schemas | PASS (every event of the run validated by `real_flow.py`) |
| Critical reservation tests execute | PASS (Grid 12/12, incl. concurrency TC-G-01/04/10/11) |
| No blocking contract mismatch | PASS with two **proposals** pending review (CP-1, CP-2) |
| Reproducible startup/smoke | PASS: [real-stack-runbook](../development/real-stack-runbook.md) |

## Commands run and results

| Command | Result |
|---|---|
| `bash scripts/stack-up.sh --build --fast` | PASS, 7/7 UP |
| `bash scripts/mvn-quiet.sh services/grid-capacity-service test` | PASS 12/12 |
| `... services/charging-session-service test` | PASS 46/46 (36 state machine + 10 integration) |
| `... services/allocation-service test` | PASS 21/21 (15 algorithm + 6 client contract) |
| `python -m pytest -q simulator/tests` | PASS 57 |
| `python tests/integration/real_flow.py` | PASS (`real-flow-20261119T075745Z.json`); earlier FAIL `...20261118T192817Z.json` kept as history (`charging.started.stationId` null, fixed) |
| `python tests/integration/real_idempotency.py` | PASS (`real-idempotency-20261119T080331Z.json`: 45 duplicates, no state/outbox change) |
| `python scripts/validate-contracts.py` | run before this file existed: only failure was the dangling link to this file; rerun required (see checklist) |
| P2 suites on Boot 4 (platform, Vehicle, Station, Metering, Incident) | **NOT RUN** this sprint after the root-build change |

A first attempt of the flow after the Grid fix died on HTTP read timeouts (machine slept, ~10 h clock jump); no evidence was written for it and it was rerun.

## Defects found and fixed (all in Person 1's trees, minimal)

Build: Boot 3.4.1 vs 4.0.9 ([ADR-0019](../decisions/0019-align-person1-services-to-boot4-keep-jpa.md)); Testcontainers 1.x vs Docker 29; resilience4j-boot3 vs Boot 4; Kafka 4 `delivery.timeout.ms` rule; 3 services missing from root build.

Grid: `Instant.MAX` expiry overflowed in the DB layer, so **every confirm failed**; `Map.of` envelope NPE on null `causationId`; `grid.reservation.adjusted` payload off-schema; outbox `jsonb` binding; **double-subtract race** in release/expiry/terminal-event (read before feeder lock; TC-G-10 saw 14 releasers); confirm could overwrite a released row; expiry release rolled back by the 409 (`noRollbackFor`). Fix = lock feeder first, then read, in all four paths.

Allocation: nested `PolicyRepository` not scanned (service could not start); claim response parsed a non-contract `claimId`; Jackson 2 `JsonNode` not deserializable by Boot 4 `RestTemplate`; 409 charger conflict swallowed by fallback so the next charger was never tried.

Session: `attempt` bumped on every transition to WAITING so later allocation events were discarded as stale; `charging.*` payloads off-schema (missing `stationId`, `energyRequestedKwh`, reasons, `previousStatus`...); `POST /sessions` returned 201 instead of contract 202; `grid.reservation.adjusted` read `newGrantedKw` instead of `newKw`; INV-6 race surfaced as raw 500 (now 409).

Simulator: idle wait for departures of already-ended sessions (made interruptible); client timeout 5 s -> 30 s.

## Contract proposals (NOT applied; need the contract-change-policy PR and the other developer's approval)

- **CP-1** `charging.failed.reason`: add `DEADLINE_INFEASIBLE` (Session currently maps it onto `ALLOCATION_ATTEMPTS_EXHAUSTED`, which loses information).
- **CP-2** `allocation.created`: add optional `attempt` (additive). Session currently derives the round itself; the discrepancy the sprint asked about is therefore handled in code but undocumented in the schema.
- `Idempotency-Key` replay on `POST /sessions` and `POST /feeders` is specified but unimplemented (Person 1 had already reported this).

## Unresolved defects / risks

1. Allocation retries `VEHICLE_UNKNOWN` indefinitely (attempt stays 1) and floods the topic with rejections; triggered by stub-era events retained in Kafka. Needs a bounded policy.
2. Person 1's Kafka error handler has no DLQ recoverer (poison messages are not dead-lettered like P2's).
3. Planned TC-G cases: TC-G-03/04/07/10/11 added; remaining planned cases not all covered.
4. Person 1 code still uses the Jackson 2 API under Boot 4 (works; follow-up).
5. Gateway and Eureka do not exist; services run with `EUREKA_ENABLED=false` and direct URLs. **NOT RUN** through the gateway.
6. Correlation IDs are not constant across a flow (about 3 distinct ids per session); tracing by correlation id is incomplete.
7. Time model caveat: services judge deadlines in wall-clock time, the simulator in simulated time; scenarios must keep energy/deadline feasible (`real-flow.json` uses speed 4; speed 60 yields `DEADLINE_INFEASIBLE`).
8. Only one scenario (2 vehicles, 1 feeder, 1 station) was run on real services. Load, spike, stress, soak, chaos and recovery experiments on the real stack: **NOT RUN**.
9. GitHub Actions CI has never run on this code. **NOT RUN**.
10. Machine is memory-starved (about 0.3 GB free); runs are slow and time out; first Allocation start takes ~110 s.

## Real-service integration checklist

- [x] 7 jars build from the root build
- [x] 7 services UP with real PostgreSQL / Kafka / Redis
- [x] Vehicle/charger/feeder registration through real APIs
- [x] `charging.requested` -> `allocation.created` -> reserve (Grid) -> claim (Station) -> confirm -> CHARGING
- [x] Telemetry -> Metering -> `meter.progress.updated` -> COMPLETED -> Grid/Station release
- [x] Feeder committed power returns to 0 kW, audit consistent
- [x] Outbox drained, no DLQ messages in the run
- [x] Duplicate delivery changes nothing (INV-8)
- [x] INV-1 held under concurrent reservations and capacity cuts (TC-G-01, TC-G-04)
- [ ] `python scripts/validate-contracts.py` rerun green now that this file exists
- [ ] P2 suites rerun on the final root build
- [ ] Chaos/recovery/consistency experiments on the real stack
- [ ] Gateway/Eureka path

## Evidence

`docs/progress/evidence/`: `real-flow-20261119T075745Z.json` (PASS), `real-idempotency-20261119T080331Z.json` (PASS), `real-flow-20261118T192817Z.json` (FAIL, history), `real-flow-20261118T194019Z.json` and `real-idempotency-20261118T194913Z.json` (PASS, but on jars before the Grid lock fix; superseded). Test-suite results are from the commands above; surefire logs in `.run/logs/` (git-ignored).
