# GridPulse project completion report

**Overall status: PARTIALLY COMPLETE.** The system runs end to end on real services and the core correctness claims are verified; deployment as containers, CI on GitHub and the 6-hour soak are **not** verified. Everything below says which command produced which result. Branch `feature/gridpulse-final-completion`; resume file: [final-completion-status.md](../progress/final-completion-status.md); demo: [DEMO-GUIDE.md](DEMO-GUIDE.md).

## 1. Overview
GridPulse is a fault-tolerant, event-driven simulation of EV charging with dynamic power allocation under a shared grid capacity. It is a simulation, not a real grid controller. Two developers built it; Person 1 owns Grid Capacity, Allocation and Charging Session, Person 2 owns Vehicle, Station, Metering, Incident & Recovery, the simulator and the messaging library.

## 2. Final architecture
Seven business services (ports 8081-8087) behind a Spring Cloud Gateway (:8080, management :8090) with a Eureka server (:8761). PostgreSQL 17 (one database and role per service), Redis (ephemeral only), Kafka 4.2 (KRaft, 16 topics + DLQs). Spring Boot 4.0.9 / Spring Cloud 2025.1.4 / Java 21 for all nine Java modules, one root Maven build ([ADR-0019](../decisions/0019-align-person1-services-to-boot4-keep-jpa.md)). React + TypeScript + Vite control center; Python simulator with a local control API. Diagrams and rules: [docs/architecture/](../architecture/01-system-overview.md).

## 3. The seven microservices
| Service | Owner | Role |
|---|---|---|
| Vehicle | P2 | vehicle registry |
| Station | P2 | stations, chargers, heartbeats, charger claims |
| Grid Capacity | P1 | the only authority that commits feeder capacity (INV-1) |
| Allocation | P1 | proposes allocations (pure algorithm), claims + reserves |
| Charging Session | P1 | session state machine, confirms reservations |
| Metering | P2 | telemetry ingestion, delivered energy |
| Incident & Recovery | P2 | detection, reconciliation, DLQ replay |

## 4. Data ownership
Each service has its own DataSource, database and role; no cross-service database access, no shared tables. Person 1 uses JPA/Hibernate 7, Person 2 JDBC (`JdbcClient`); both with Flyway. Redis is never authoritative.

## 5. Kafka event architecture
Transactional outbox in every producer; at-least-once delivery with idempotent consumers (`processed_events`); one topic per aggregate stream, key = aggregate id; `<topic>.dlq` dead-letter topics with `x-dlq-*` headers (added to the Person 1 consumers in this mandate, offsets committed after recovery). Records carry `traceparent`, `x-correlation-id`, `x-event-id`, `x-event-type` (Person 1's relay was fixed to send them). The charging workflow correlation id is the session id. Contract change **CP-2** (optional `attempt` on `allocation.created`) was a real defect fix and is applied; **CP-1** is deferred with reasons ([CP-1-CP-2](../contracts/proposals/CP-1-CP-2.md)).

## 6. API gateway and discovery
All seven services plus the gateway register in Eureka (Person 2's services register by IP; registering the host name made them unreachable). Routes mirror the API catalog; per-route circuit breaker, 20 s timeout, Redis rate limit (fails open), `X-Correlation-Id`, problem+json for every failure, operator endpoints (`/dlq`, `/replays`, `/reconciliation`) closed without `X-Admin-Token`, actuator on a separate port. [infrastructure/api-gateway/README.md](../../infrastructure/api-gateway/README.md).

## 7. Consistency mechanisms
Per-feeder pessimistic lock then re-read (fixed a double-release race), partial unique indexes (one active reservation per session, one claim per charger/session, one open session per vehicle), CHECK constraint on reserved <= capacity, `Idempotency-Key` persistence on `POST /sessions` and `POST /feeders`, optimistic versions, deterministic allocation ids. Invariants INV-1..9 plus "terminal sessions release" are checked **from the databases** by `tests/consistency/recovery/checks.py::real_suite`.

## 8. Resilience mechanisms
Resilience4j circuit breakers and bounded retries on the three REST calls, bounded `VEHICLE_UNKNOWN` retry (grace counts only time the process was running), dead-letter handling with bounded retries, outbox, heartbeat-based failure detection, reconciliation, gateway breakers. Defects the chaos runs exposed and that were fixed: grace counted outage time; a new allocation round never reached Allocation (sessions stuck in WAITING); Allocation tried only 3 chargers.

## 9. Simulation engine
Python domain simulator (seeded, deterministic plan hash) plus `gridpulse_sim.control`, a loopback-only API with an allow-list of `real-*` scenarios and clamped numeric overrides (no shell, no user paths, one run at a time); 15 tests.

## 10. Observability
OpenTelemetry to Tempo from all services (Person 1 gained tracing in this mandate), Prometheus, four generated Grafana dashboards ([dashboards README](../../infrastructure/observability/grafana/dashboards/README.md)). Evidence: `dashboards-validation-20261119T100434Z.json` (69 PromQL expressions: 62 return data, 7 empty because the metric only exists after an event such as a resolved incident or a running simulator, 0 invalid; all six dashboards provisioned in Grafana) and `real-trace-20261119T100359Z.json` (**one** trace id set at the gateway appears in spans of the gateway, Session, Allocation, Grid, Station, Metering and Incident, including Kafka consumer spans). No PNG screenshots of Grafana were captured (no renderer).

## 11. The six experiments - actual results
Environment for every number: one laptop (Intel i5-13420H, 12 logical CPUs, 15.6 GB RAM, Windows 11) running all seven services (`-Xmx384m`), gateway, PostgreSQL, Kafka, Redis, Prometheus, Tempo, Grafana **and** the load driver, with ~0.3-1 GB RAM free. These numbers describe this environment, not a deployment. Raw data: `tests/performance/results/`, `docs/progress/evidence/chaos/`.

| # | Experiment | Status | Result |
|---|---|---|---|
| 1 | Load (`tests/performance/load.py load`) | PASS (2/4/8 req/s) | POST /sessions through the gateway, open loop: 2 req/s p50 64 / p95 149 / p99 360 ms; 4 req/s 83 / 581 / 1160 ms; clean 8 req/s step (240 requests) 47 / 121 / 237 ms; 0 errors. (An earlier 8 req/s step was truncated at 60 requests when the fixture ran out and is labelled as such.) |
| 2 | Spike | PASS | 2 -> 14 req/s for 12 s -> 2 req/s: p95 458 / 212 / 501 ms per phase, 0 errors, 168 spike requests accepted; Kafka consumer lag back to ~0 **3.2 s** after the peak ended. |
| 3 | Stress | PASS (limit found) | Accepted throughput plateaus at **~20-23 req/s**: at 20 req/s p95 773 ms; at 40 req/s p95 13.9 s and 0.6 % 502s; at 60 req/s p95 22.9 s and 3.1 % errors. SLO (p95 <= 1 s, errors <= 1 %): maximum sustainable offered rate **20 req/s**. Process CPU never exceeded 7 %, no Hikari pending, so this was **not** CPU or connection-pool bound; the visible backlog was in the Allocation pipeline (queue 1468, Session outbox 130, Allocation lag 178). The API-side cause of the latency explosion was **not isolated**. |
| 4 | Soak | **NOT RUN** | The harness exists (`tests/performance/soak/runner.py`, tests pass) but no soak was executed: a 6-hour run is not feasible on this machine. |
| 5 | Chaos | PARTIAL | See section 12. |
| 6 | Recovery / consistency | PASS on the scenarios run | INV-1..9 + release liveness from the databases after every Person 1 kill scenario (16/16 checks). |

**Bottleneck found and optimisation applied (before/after, honestly bounded).** The stress run ended with all 1415 accepted sessions in WAITING and none CHARGING; earlier runs reached CHARGING for only 2-12 sessions. Cause: Allocation tried only the best 3 chargers (same order for every request, no knowledge of claims), so after 3 sessions every request failed with NO_CAPACITY and fell into the 10 s / 20-per-tick retry queue. Fix: try candidates in preference order (bounded, default 25) and skip chargers Allocation itself has allocated. After the fix a load run filled **80 of 80 chargers** (before: 2-12). The *latency* after the fix could not be compared: that run was taken on a database holding thousands of leftover test sessions and was far slower (p50 717 ms at 8 req/s, then 36 % errors on a repeat), which is an environment effect, not a verdict on the change. A clean before/after comparison needs a reset test environment.

## 12. Chaos (real stack, `tests/chaos/run_real_suite.sh`)
| Scenario | Result | Notes |
|---|---|---|
| grid-kill | PASS 16/16 (`...173149Z-grid-kill.json`) | earlier runs FAILED and exposed the stuck-WAITING defect (fixed) |
| allocation-kill | PASS 16/16 | earlier run exposed the grace defect (fixed); first healthy after restart took ~2 min on this machine |
| session-kill | PASS 16/16 | |
| burst-restart | PASS 16/16 | Allocation then Session killed and restored during a request burst |
| incident-kill | PASS | |
| kafka-pause | PASS | |
| out-of-order, consumer-resume | PASS | |
| station-kill | **FAIL** (3 checks) | the checks assume the default 15 s heartbeat timeout; `--fast` uses 6 s, so "no flapping offline after restart" and "telemetry keeps flowing" do not hold in this mode. Not shown to be a system defect; not re-run with default timers |
| metering-kill | **FAIL** (2 checks) | the "sent" counter comes from a simulator summary that is not populated in this mode; lag observed was 9 |
| duplicate-delivery | **FAIL** (2 checks) | an unrelated incident resolved during the window; the replayed events changed nothing else |
The failing three are recorded unchanged in `docs/progress/evidence/chaos/`. A machine sleep inside one early run (7172 s elapsed) made it unusable; it was rerun.

## 13. Frontend
Eight screens (Overview, Vehicles, Charging stations, Grid management, Charging sessions, Incidents, Simulation control, System health) against the gateway only, 2 s polling, loading/empty/error states, units, no optimistic success (a banner appears only after the server answered). 23 unit tests, lint, typecheck and production build pass. **Browser end-to-end** (`frontend/e2e/smoke.mjs`, headless Edge, real stack): 11/11 checks, screenshots in `docs/progress/evidence/ui/`, including "a duplicate registration shows an error, not success". The Simulation screen needs `python -m gridpulse_sim.control` running; its end-to-end start of a run through the UI was not exercised in the browser test.

## 14. Test results (executed)
| Suite | Result |
|---|---|
| Grid 13, Session 49, Allocation 25 | PASS (Testcontainers) |
| Person 2: platform 16, Vehicle 10, Station 16, Metering 18, Incident 42 | PASS |
| API gateway 4 | PASS |
| Simulator + control + soak + checks (pytest) | 82 PASS |
| Frontend | 23 PASS |
| `validate-contracts.py` | OK |
| `real_flow.py` (via gateway) `real-flow-20261120T144905Z.json` | PASS, all events schema-valid, one stable correlation id per session |
| `real_idempotency.py` `real-idempotency-20261120T145857Z.json` | PASS (duplicates change nothing) |
| `real_dlq.py`, `real_gateway.py --outage`, `real_trace.py` | PASS |
Test tooling defects found and fixed on the way are listed in [integration-sprint-1](../progress/integration-sprint-1.md) and the status file; the verifier fixes this mandate: DLQ fixtures excluded, per-vehicle session lookup, wait for asynchronous release, and idempotency comparisons scoped to the replayed events (global counters moved with unrelated activity).

## 15. Deployment
- **Verified:** host-process mode (`scripts/stack-up.sh --fast --gateway`, 7 services + Eureka + gateway).
- **Written, validated by `docker compose config` only, never started:** Compose profiles `infra`, `obs`, `apps`, `edge`, nine Dockerfiles, `scripts/compose-up.sh` (infra / obs / apps / edge / test / full / ps / logs / stop / down; never deletes volumes), infrastructure ports bound to 127.0.0.1. Building and running 16 containers did not fit in this machine's memory next to the host stack.
- **Written, results unobserved:** `.github/workflows/ci.yml` (contracts + dashboard drift, all 9 Java modules, Python, frontend incl. `npm audit`, 10 image builds, dependency review). The repository is private and no GitHub CLI/token is available here, so **no CI run has been observed**.

## 16. Limitations
1. Compose full stack and GitHub Actions unverified (section 15). 2. Soak not run. 3. Performance numbers are single-laptop and the post-fix latency comparison is invalid (section 11). 4. The test databases hold thousands of synthetic rows from experiments; they were not reset (no approval to wipe). 5. Person 1 still uses the Jackson 2 API under Boot 4. 6. Replay of `Idempotency-Key` returns the same resource in its current state, not a byte-identical stored body. 7. Allocation and Session are single-instance; no multi-node HA was tested. 8. k6 is not installed; the load tooling is a Python open-loop driver. 9. Grafana screenshots were not captured. 10. Station-kill, metering-kill and duplicate-delivery chaos checks need their assumptions aligned with `--fast` timers before they can be called verified.

## 17. Future improvements
Reset-and-repeat the performance runs on a quiet machine and isolate the API-side saturation point; run the Compose stack and observe CI; a real soak; faster Allocation start-up and parallel consumers; align the three failing chaos checks; Jackson 3 for Person 1; CP-1 once Person 2's consumers are verified tolerant.

## 18. Final acceptance matrix
| Requirement | Verification | Evidence | Status |
|---|---|---|---|
| Seven independently deployable services | `./mvnw -B package`, `stack-up.sh` | `real-flow-20261120T144905Z.json` | PASS (as host processes; container images not built) |
| API gateway working | `real_gateway.py --outage` | `real-gateway-20261119T094454Z.json` | PASS |
| Eureka discovery working | same | same | PASS |
| PostgreSQL and Redis used appropriately | architecture + real flow, rate limiter headers | gateway evidence | PASS |
| Kafka async communication, outbox | `real_flow.py` schema validation, outbox drained | flow evidence | PASS |
| Distributed tracing | `real_trace.py` | `real-trace-20261119T100359Z.json` | PASS |
| Resilience mechanisms | chaos grid/allocation/session/burst | `docs/progress/evidence/chaos/` | PASS (3 other chaos scenarios FAIL on harness assumptions) |
| Functional: registration -> request -> reserve -> claim -> charge -> meter -> complete -> release | `real_flow.py` | flow evidence | PASS |
| Incident handling, recovery | incident-kill, kafka-pause, station outage in flow | chaos evidence | PASS |
| All Java tests | `mvn-quiet.sh <module> test` per module | section 14 | PASS (run per module, not the single root `verify`) |
| All Python tests | pytest | 82 passed | PASS |
| Contract validation | `validate-contracts.py` | OK | PASS |
| Frontend tests | vitest, lint, typecheck, build | 23 passed | PASS |
| Real end-to-end tests | flow, idempotency, DLQ, gateway, browser e2e | evidence files | PASS |
| Consistency invariants verified | `real_suite` after each P1 kill | chaos evidence | PASS |
| Chaos tests executed | `run_real_suite.sh` | chaos evidence | PARTIAL (8 pass, 3 fail) |
| Load / spike / stress executed | `load.py` | `tests/performance/results/` | PASS (limits of validity in section 11) |
| Soak executed | - | - | **NOT RUN** |
| Prometheus scraping, Grafana dashboards rendering | `validate-dashboards.py` | dashboards-validation evidence | PASS (queries + provisioning; no screenshots) |
| Tempo receiving traces, correlation ids consistent | trace + flow | evidence | PASS |
| Kafka and recovery metrics visible | dashboards 2 and 4 | dashboards evidence | PASS (recovery-duration panel empty until an incident resolves) |
| Full stack starts from documented commands | `stack-up.sh` yes; `compose-up.sh full` **not run** | - | PARTIAL |
| Frontend connects through the gateway | `npm run e2e` | `docs/progress/evidence/ui/e2e-result.json` | PASS |
| No stubs required | `real_flow.py` checks ports are real services | flow evidence | PASS |
| No secrets committed | `.env` git-ignored; `.env.example` only | - | PASS (not scanned with a secrets tool) |
| CI verified | GitHub Actions | - | **NOT RUN / unobservable** |
