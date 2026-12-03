# HANDOFF TO CODEX - Person 2 implementation, continue from this exact point

> **HISTORICAL SNAPSHOT - superseded.** The current state of the whole project is in [docs/final/PROJECT-COMPLETION-REPORT.md](../final/PROJECT-COMPLETION-REPORT.md) and [final-completion-status.md](final-completion-status.md). This file is kept as a record of how the project looked on the date it describes; statements below about missing services, stubs, unavailable Boot 4.0.9 or unwritten components are **no longer true**.


_Written 2026-11-14 by Claude Code, mid-task, at the user's request. Read this whole file first. It is deliberately long: you have none of the conversation that produced the repository._

You are continuing as **Person 2** (Simulation, Events and Resilience) of the two-person GridPulse student team. The user is Person 2. **Person 1's work (Grid Capacity, Allocation, Charging Session) is being built by someone else in parallel and does not exist in this repository yet** - everything of theirs is replaced by contract-compliant stubs.

---------------------------------------------------------------------------------------------------

## 0. Non-negotiable rules from the user (obey exactly)

1. **Do NOT add yourself (or Claude) as co-author.** No `Co-Authored-By:` trailers, no "Generated with" lines, in commits or PR text.
2. **Commit and push regularly** to `origin` branch **`dev/person2`**. The user said "keep committing and pushing regularly". Never push to `main` for this work. Never force-push, never delete branches.
3. Work only in Person 2's areas. **Do not modify Person 1's service implementations** (`services/grid-capacity-service`, `allocation-service`, `charging-session-service`). Do not silently change shared contracts (`docs/contracts/**`, `infrastructure/kafka/topics.tsv`): follow `docs/contracts/contract-change-policy.md`; additive changes only unless the user agrees. (Two additive contract edits already made: see section 7.)
4. **Never claim tests passed unless you ran them and saw the output.** Say which command. Keep "verified against a stub" distinct from "verified against Person 1's real services". Integration-dependent checks must be reported `PENDING`, not `PASS`.
5. **Destructive/chaos actions**: only against the isolated local stack, only through `tests/chaos/chaos.py` (it has safety gates). Never kill by port or by wildcard. Never touch containers/processes that belong to other projects on this machine (see section 3: `mosaic-*` containers, a native Windows `postgres.exe` on 5432, another Redis on 6379).
6. Keep documentation synchronized with behaviour; record architectural deviations as ADRs (append-only). Update `docs/progress/person2-status.md` after meaningful changes.
7. No secrets in Git (`.env` is git-ignored; only `.env.example`). No new technology/infrastructure beyond the approved stack without an ADR.
8. When finished (or blocked) the final report must follow section 12.

The persistent project rules also live in `CLAUDE.md` (read it) - it applies to you too even though it is named for Claude.

---------------------------------------------------------------------------------------------------

## 1. Project in one page

**GridPulse**: fault-tolerant event-driven microservices simulation of EV charging under shared feeder capacity. Seven business services + gateway (:8080) + Eureka (:8761). Ports: Vehicle 8081, Station 8082, Grid Capacity 8083, Allocation 8084, Charging Session 8085, Metering 8086, Incident & Recovery 8087.

- **Person 2 owns:** Vehicle, Station, Metering, Incident & Recovery services; Python simulator; Kafka pipelines/replay; chaos + recovery experiments; `libs/gridpulse-platform` **messaging** package.
- **Person 1 owns:** Grid Capacity, Allocation, Charging Session, `libs/gridpulse-platform` **web** package (I wrote a *provisional* web package - see section 7), gateway/Eureka, Grafana infra, React dashboard, CI.
- Stack (verified versions): Java 21 target (JDK 25.0.2 installed, compiled with `--release 21`), **Spring Boot 4.0.9**, Spring Cloud 2025.1.4, Maven 3.9.16 (wrapper `./mvnw`), PostgreSQL 17.11, Redis 8.6.8, Kafka 4.2.2 (KRaft, `apache/kafka`), Testcontainers 2.0.5, Prometheus v3.15.1, Grafana 13.0.13, Tempo 2.10.10, Python 3.13, `confluent-kafka` 2.16, httpx, numpy, jsonschema, pytest.
- **Authoritative docs** (read before changing behaviour): `docs/architecture/05-consistency-and-transactions.md` (invariants INV-1..9, reservation protocol, state machine, outbox, reconciliation R1-R5), `03-communication-patterns.md` (Kafka rules), `04-data-architecture.md`, `06-resilience-and-recovery.md`, `docs/contracts/openapi/*.yaml` and `docs/contracts/events/schemas/*.json` (machine-readable truth), `docs/services/*.md` (per-service spec), `docs/development/person2-plan.md` (task IDs P2-xx), `docs/experiments/*.md`.

---------------------------------------------------------------------------------------------------

## 2. Exact repository state at handoff

- Branch: **`dev/person2`**, tracking `origin/dev/person2`. `main` holds only the architecture/foundation commits (do not touch).
- Last pushed commit: `8c83397 feat(chaos): chaos framework with safety gates, recovery/consistency check library, 8 scenarios`.
- **Uncommitted changes exist** (all intentional; commit them first, see section 8 step 1):

| File | What | Verification status |
|---|---|---|
| `services/station-service/.../LivenessService.java` | **Startup grace** fix: no heartbeat-timeout detections until one full timeout after process start (fixes real bug found by chaos, section 6) | **VERIFIED**: `scripts/mvn-quiet.sh services/station-service verify` -> 15 tests, 0 failures |
| `services/station-service/.../StationApiIT.java` | new test `afterAServiceRestartStaleScoresAreNotHeldAgainstStationsUntilOneFullTimeoutHasPassed`; one assertion scoped to its own station | verified (same run) |
| `simulator/gridpulse_sim/metrics.py` (new), `cli.py` (`--metrics-port`), `tests/test_runner.py` (+1 test) | Prometheus text endpoint for the simulator (request rate/errors, telemetry rate/errors, sessions requested, active sessions) | **VERIFIED**: `python -m pytest -q simulator/tests` -> 54 passed |
| `infrastructure/observability/prometheus/prometheus.yml` | added job `gridpulse-simulator` -> `host.docker.internal:9108` (shared file, additive) | syntax only (YAML parses); not scraped yet |
| `tests/chaos/chaos.py` | quiescence + diff in duplicate-delivery, summary fix, stronger claims check | duplicate-delivery run passed after the fix; **station-kill claims check edit NOT re-run** |
| `scripts/mvn-quiet.sh`, `scripts/dev/gen_scenarios.py`, `scripts/dev/gen_service_poms.py`, `.gitignore` | helpers + ignore `tests/chaos/results/` | helper syntax-checked only |
| `docs/progress/CODEX-HANDOFF.md`, `AGENTS.md` | this handoff | n/a |

- **Untracked noise** to ignore/delete: `tests/chaos/results/*` (now git-ignored).
- **No services are running.** Infra containers (`gridpulse-postgres-1`, `-redis-1`, `-kafka-1`) are running (`docker ps`). Tempo/Prometheus/Grafana (`obs` profile) are NOT running.

### Test inventory (all executed by me unless marked)
| Module | Command | Result |
|---|---|---|
| `libs/gridpulse-platform` | `scripts/mvn-quiet.sh libs/gridpulse-platform verify` | 16 pass (9 `MessagingIT` + 7 `WebIT`) |
| `services/vehicle-service` | `... verify` | 10 pass |
| `services/station-service` | `... verify` | **15 pass** (incl. new startup-grace test) |
| `services/metering-service` | `... verify` | 18 pass (7 unit + 11 IT incl. consumer restart) |
| `services/incident-recovery-service` | `... verify` | 42 pass (8 rules/state machine, 10 HTTP-client, 24 IT incl. event-time + stale-guard) |
| `simulator` | `cd simulator && python -m pytest -q tests` | **54 pass** |
| contracts | `python scripts/validate-contracts.py` | OK (23 events, 8 OpenAPI, 12 scenario files, ~350 doc links) |
| standalone smoke | `python tests/integration/p2_smoke.py` | **32/32 PASS** (evidence: `docs/progress/evidence/p2-smoke-20261113T190517Z.json`) |

Total verified: ~101 Java tests + 54 Python tests + 32 smoke checks. The Station jar built into `services/station-service/target/` by the last `verify` already contains the fix.

---------------------------------------------------------------------------------------------------

## 3. Environment on this machine (Windows 11, Git Bash) - READ, these cost me hours

- Shell: Git Bash (use `bash scripts/*.sh`). PowerShell also available. When passing container paths to `docker exec` from Git Bash set `MSYS_NO_PATHCONV=1`.
- Workdir: `c:\mishka\projects\GridPulse` (`/c/mishka/projects/GridPulse` in Git Bash).
- **Port conflicts (not ours, do not kill):**
  - **5432**: a native Windows `postgres.exe` service owns it. GridPulse therefore uses **`POSTGRES_PORT=5433`** (set in the local, git-ignored `.env`). The services read `${POSTGRES_PORT:5432}`. If `.env` is missing, recreate: `cp .env.example .env` then set `POSTGRES_PORT=5433` and `REDIS_PORT=6380`. (The first symptom of getting this wrong is `password authentication failed for user "gp_..."`: you are talking to the wrong Postgres.)
  - **6379**: another project's `mosaic-redis-1`. GridPulse uses **`REDIS_PORT=6380`**.
  - Other projects' containers (`mosaic-*`) are not ours: never stop/remove them.
- `.env` (git-ignored) values used: `GP_DB_PASSWORD=change-me-services`, `GRAFANA_ADMIN_PASSWORD=change-me-grafana`, `POSTGRES_PORT=5433`, `REDIS_PORT=6380`. `docker compose` reads them via `scripts/infra-up.sh`.
- JDK 25 builds with `maven.compiler.release=21`. Maven: use **`./mvnw`** (wrapper at repo root, Maven 3.9.16). A Maven also exists at `~/.m2/wrapper/dists/apache-maven-3.9.16/*/bin/mvn.cmd`.
- **A running service locks its jar on Windows** -> `package`/`verify` fails at `spring-boot:repackage`. Always `bash scripts/p2-down.sh` before building (`p2-up.sh --build` does it for you).
- Windows process quirks: the Python launcher spawns a child, so a recorded PID may not be the real process; Windows lets two processes bind the same port. `scripts/p2-down.sh` therefore also kills **by command line pattern** via `scripts/p2-kill-orphans.ps1` (matches only our four service jars and `p1_stubs.py`). The stub now binds exclusively (`allow_reuse_address=False`).
- Git prints endless `LF will be replaced by CRLF` warnings: harmless; `.gitattributes` forces LF for source files. Use `git ... 2>/dev/null` or `-q`.
- Raw Maven/Kafka output is unreadable (Kafka client config dumps). Use `scripts/mvn-quiet.sh <module> verify` (logs to `.run/logs/mvn-<module>.log`).
- Integration tests use Testcontainers (Docker daemon must be running; images `postgres:17.11-alpine`, `apache/kafka:4.2.2`, `redis:8.6.8-alpine` are cached locally). Each `*IT` class takes 50-140 s. Surefire is configured to run `*Test` and `*IT`.
- Pre-create Kafka topics in tests that read with a fresh consumer (a consumer that subscribes before the topic exists will not notice it for minutes).
- If a tool refuses to start a Python heredoc edit because of `\n` escaping, edit with the file-edit tool instead (several scripted replacements silently failed on `\\n` strings; check with `grep` after).

---------------------------------------------------------------------------------------------------

## 4. How to resume (copy/paste)

```bash
cd /c/mishka/projects/GridPulse
git status && git log --oneline | head -3            # expect branch dev/person2 and the uncommitted files above
docker ps --format '{{.Names}} {{.Status}}'           # expect gridpulse-postgres-1 / -redis-1 / -kafka-1 healthy
test -f .env || { cp .env.example .env; sed -i 's/^POSTGRES_PORT=.*/POSTGRES_PORT=5433/; s/^REDIS_PORT=.*/REDIS_PORT=6380/' .env; }
bash scripts/infra-up.sh                              # postgres, redis, kafka + 16 topics (idempotent); `obs` profile: scripts/infra-up.sh obs
bash scripts/p2-up.sh --build --fast                  # builds 4 jars, starts them + Person 1 STUBS (:8083/:8085), waits for health
python tests/integration/p2_smoke.py                  # 32 checks, ~2 min, expect "SMOKE TEST PASSED"
python tests/chaos/chaos.py list                      # scenarios; `run <name> --dry-run` prints the plan
bash scripts/p2-down.sh                               # stop our processes (never touches anything else)
```
`--fast` sets `HEARTBEAT_TIMEOUT_SEC=6 PROGRESS_MIN_INTERVAL_MS=500 RECONCILIATION_INTERVAL_MS=15000 TELEMETRY_SILENT_AFTER_SEC=45`. Logs: `.run/logs/<service>.log`. Per-module tests: `scripts/mvn-quiet.sh services/<svc> verify` (stop services first).

---------------------------------------------------------------------------------------------------

## 5. What exists (map)

```
libs/gridpulse-test-support   shared Testcontainers singletons, SchemaAssertions (validates events vs docs/contracts JSON Schemas), EventFixtures, KafkaTestClient
libs/gridpulse-platform       messaging: EventEnvelope/EventCodec, OutboxWriter (MANDATORY tx), OutboxRelay (polling, advisory lock), EventProcessor (idempotent consumer),
                              DlqPublisher + error handler (3 retries -> <topic>.dlq), RetentionJobs.   web (PROVISIONAL, Person 1 owns): problem+json, correlation filter, IdempotencyStore
services/vehicle-service      :8081 CRUD, Idempotency-Key, optimistic lock, outbox vehicle.registered/updated
services/station-service      :8082 stations/chargers, derived charger status, exclusive claims (partial unique indexes), Redis heartbeats + detector (startup grace), faults,
                              consumes session + incident events
services/metering-service     :8086 batch Kafka ingest -> daily-partitioned meter_readings, cumulative-energy semantics (MAX never SUM), parked readings rebuilt on charging.started,
                              rate-limited meter.progress.updated, Redis feeder load, per-reading DLQ
services/incident-recovery-service :8087 incidents (DB-enforced dedup, state machine OPEN/MITIGATING/RESOLVED), event rules, telemetry-silence detector (+systemic guard),
                              escalation, event-time guard (V2 subject_state), reconciliation R1-R5 via OwnerApi (HTTP, timeouts, retry, circuit breaker), DLQ list/replay (ledger)
simulator/                    gridpulse_sim: scenario.py (schema+semantic validation), plan.py (PURE seeded plan, sha256), physics.py, clock.py, runner.py, api.py, telemetry.py,
                              load.py (high-load mode), metrics.py (NEW), cli.py; scenarios/*.json (9 + smoke + chaos); tests/ (54)
tests/stubs/p1_stubs.py       STUB of Grid (:8083) + Session (:8085) + "allocation" via the REAL Station claim API; every emitted event is validated against the JSON Schemas
tests/integration/p2_smoke.py standalone end-to-end smoke test
tests/chaos/chaos.py          chaos experiments + safety gates; results -> tests/chaos/results/*.json (git-ignored)
tests/consistency/recovery/checks.py  reusable checks returning PASS/FAIL/PENDING with verified_against (real|stub|p2|kafka)
scripts/                      infra-up/down, p2-up/down/kill-orphans.ps1, mvn-quiet.sh, validate-contracts.py, dev/ (generators)
```
Design deviations from the original docs are listed in section 7.

---------------------------------------------------------------------------------------------------

## 6. The chaos findings so far (this is the project's most valuable evidence - keep it honest)

Results are in `tests/chaos/results/*.json` (git-ignored; copy keepers to `docs/progress/evidence/`).

| Scenario | Result | Notes |
|---|---|---|
| `consumer-resume` | PASS 3/3 | isolated topic+group; 3000 msgs, hard crash at ~1324, **0 lost, 24 re-delivered** (bound 350), partition order kept |
| `out-of-order` | PASS 4/4 | 120 shuffled readings from 2 producers -> stored 120, latest follows highest seq, 0 gaps; stale `station.offline` after newer `station.online` opened **no** incident |
| `duplicate-delivery` | PASS 7/7 | 540 duplicate messages injected; state identical; no new eventIds; duplicate counters rose; 0 duplicate incidents. (Two earlier FAILs were bugs in MY test: environment not quiescent; compared record count instead of distinct eventIds.) |
| `station-kill` | **FAIL 1 of 7 at the time -> real bug found, fix written and unit/IT verified, experiment NOT yet re-run** | After a SIGKILL + restart of Station, **3 of 4 stations flapped OFFLINE** within 14 s: Redis heartbeat scores were stale only because the *service* was down. Fix: startup grace (`LivenessService.detectOnce` returns 0 until one heartbeat timeout after process start). Other checks passed: blast radius contained, telemetry kept flowing (+152 readings), claims survived, INV-3 holds, restart-to-healthy was 51 s. |
| `metering-kill`, `incident-kill`, `kafka-pause` | **NOT RUN YET** | implemented in `chaos.py`, never executed |
| `allocation-harness` | SKIPPED by design | needs Person 1's Allocation Service; prints PENDING |

---------------------------------------------------------------------------------------------------

## 7. Deviations / decisions NOT yet recorded in ADRs (you must write them down)

1. **JDBC (`JdbcClient`) + Flyway instead of Spring Data JPA** in all four services (concurrency-critical SQL such as `ON CONFLICT`, partial unique indexes, `RETURNING`; fewer Boot-4 modularization risks).
2. **Outbox relay uses a transaction-level advisory lock (`pg_try_advisory_xact_lock`) instead of `FOR UPDATE SKIP LOCKED`** -> strict per-key order with multiple instances; throughput bound = one relay per DB. Amends ADR-0007 and `docs/architecture/05` section 6. `outbox_events.payload` stores the complete envelope.
3. **Provisional `web` package inside `libs/gridpulse-platform`** (problem+json handler, correlation filter, IdempotencyStore) written by me although Person 1 owns it (task P1-03). Flagged in `libs/gridpulse-platform/README.md`. Person 1 may replace it; keep the documented error codes.
4. **Idempotent replay status = 200 + header `Idempotent-Replay: true`** (matches OpenAPI). `docs/contracts/error-handling.md` rule 4 still says "original status (201/202)": **fix that doc line**.
5. **Metering energy semantics**: `cumulativeEnergyKwh` is cumulative per session; delivered = `MAX`, never `SUM`; PK `(session_id, seq, measured_at)` because the table is range-partitioned (a retransmission carries the same `measuredAt`); no DEFAULT partition; partitions created on demand before insert.
6. **Telemetry batch listener has its own error handler** (retry forever, capped backoff, never DLQ valid readings); invalid readings are DLQ'd individually inside `IngestService`.
7. **Incident service**: unique open incident per `(type, subject)` is a DB partial unique index; `openedAt/resolvedAt` use **event time**; `V2__subject_state.sql` event-time guard drops stale replayed station/charger events; systemic telemetry silence raises ONE `TELEMETRY_SILENT` incident with `subjectType=TOPIC` (Station only reacts to `CHARGER`), probe/cooldown releases a charger faulted for silence after 30 s; reconciliation repairs only on the **second consecutive observation** (R4 never auto-repaired); one reconciliation run at a time (unique partial index on `RUNNING`).
8. **Additive contract changes** (policy: additive = compatible): `incident-recovery-service.yaml` `DlqTopic.unreplayed`; simulator `scenario.schema.json` optional `targets.{vehicle,station,grid,session}Url` and `faults.chargerFaultDurationSimSec`. Vehicle "status" from the kickoff brief is **not implemented** because the approved Vehicle contract has no status field.
9. Eureka client dependency is present in every service but **disabled** (`eureka.client.enabled=${EUREKA_ENABLED:false}`); never tested enabled (no Eureka server exists yet).
10. Plan generator keeps `target >= initial + 2` (was +10; the +10 rule silently forced >= 6 kWh sessions and was a bug).
11. Kafka producer config: `acks=all`, idempotence, `request.timeout.ms=15000`, `delivery.timeout.ms=60000` (a first attempt with `delivery.timeout.ms=30000` was rejected by Kafka: must be >= request.timeout + linger).
12. OTLP *metrics* export is disabled (`management.otlp.metrics.export.enabled=false`); metrics go through Prometheus.

---------------------------------------------------------------------------------------------------

## 8. ORDERED TODO (do in this order; commit+push after each numbered step)

1. **Commit & push the pending work** (section 2 table). Message: `fix(station): startup grace...`, `feat(simulator): prometheus metrics endpoint`, `chore: dev helpers`. No co-author line. Then `git push origin dev/person2`.
2. **Re-run the Station experiment against the fixed jar**: `bash scripts/p2-up.sh --build --fast` then `python tests/chaos/chaos.py run station-kill --duration-sec 20 --confirm-destructive`. Expect all checks PASS (incl. "no false station.offline after restart"). If a check still fails, diagnose from `.run/logs/station-service.log` and `tests/chaos/results/<ts>-station-kill.json`; do not weaken the check.
3. Run the remaining destructive scenarios, one at a time, each followed by a smoke re-check: `metering-kill` (20 s), `incident-kill` (45 s; uses `smoke.json` traffic), `kafka-pause --confirm-destructive --allow-infra` (20 s; pauses only `gridpulse-kafka-1`, always unpaused in `finally`). For every FAIL decide: product bug (fix + regression test) vs test flaw (fix test, explain). Copy passing result JSONs to `docs/progress/evidence/`.
   - Known risk: `metering-kill` accounting uses the Metering API `readingCount` sum vs simulator `telemetryReadingsSent`; sessions cancelled by the simulator's `depart` still count (readings stay).
   - Known risk: `incident-kill` expects `recovery time ~ (station.online - station.offline)` event-time difference within 3 s.
4. **Observability verification (UNVERIFIED so far):**
   - Start `bash scripts/infra-up.sh obs`; run the smoke test; confirm Prometheus (`http://localhost:9090/targets`) scrapes `host.docker.internal:8081/8082/8086/8087` (on Windows Docker Desktop) and that these appear: `gridpulse_outbox_pending`, `gridpulse_events_duplicate_total`, `gridpulse_event_processing_seconds_bucket`, `gridpulse_dlq_messages_total` (only after a DLQ event), `gridpulse_meter_readings_*`, `gridpulse_incidents_open`, `gridpulse_chargers`, `kafka_consumer_fetch_manager_records_lag_max` (**check whether this exists; if not, enable/derive consumer-lag differently, e.g. via `kafka-consumer-groups` in chaos tooling or a Micrometer binder**).
   - **Tracing**: services export OTLP/HTTP to `http://localhost:4318/v1/traces` via `management.opentelemetry.tracing.export.otlp.endpoint` (**property name NOT verified for Boot 4.0.9** - check `spring-boot-opentelemetry` metadata/jar; fix in all four `application.yml` if wrong). Verify one trace spans REST -> outbox row (`headers.traceparent`) -> Kafka header -> consumer (Tempo query: `http://localhost:3200/api/traces/<traceId>`). The outbox stores `traceparent` and the relay sets it as a Kafka header; `spring.kafka.listener.observation-enabled=true` continues it on consume. Also verify `X-Correlation-Id` propagation REST->event `correlationId`->logs.
5. **Grafana dashboards** (Person 2's, do not overwrite shared ones): create `infrastructure/observability/grafana/dashboards/gp-kafka-events.json` and `gp-resilience-chaos.json` (datasource uid `prometheus`; provisioning already mounts the folder). Panels: outbox pending/oldest age; consumer lag; `histogram_quantile(0.95, sum by (le,eventType)(rate(gridpulse_event_processing_seconds_bucket[1m])))`; duplicates rate; DLQ count; ingest lag + readings/s; vehicles registered rate; stations by status; chargers by status; availability ratio; incidents open by type; incident recovery p95 (`gridpulse_incident_recovery_seconds_bucket`); `gridpulse_events_ignored_total`; reconciliation findings; simulator panels (`gridpulse_sim_http_requests_total`, `..._errors_total`, `..._telemetry_readings_total`, `..._active_sessions`). Validate JSON parses; load in Grafana (`http://localhost:3000`, admin/`GRAFANA_ADMIN_PASSWORD`) and confirm panels render data after a smoke run. Update `infrastructure/observability/grafana/dashboards/README.md`.
6. **`scripts/kafka-reset-offsets.sh`** (task P2-12): wraps `kafka-consumer-groups.sh --reset-offsets` inside `gridpulse-kafka-1`; default dry-run; `--execute` required; refuse to touch the real service groups (`station-service`, `metering-service`, `incident-recovery-service`, `vehicle-service`, `allocation-service`, `charging-session-service`, `grid-capacity-service`) unless `--allow-service-group`; require the group to be inactive (Kafka enforces); document in `docs/experiments/recovery-consistency.md` (RC-07). Test it against an isolated `chaos-*` group (reuse the `consumer-resume` pattern) - do NOT reset shared groups casually.
7. **Recovery/consistency helpers** (`tests/consistency/recovery/checks.py` exists): add a pytest wrapper `tests/consistency/recovery/test_checks_offline.py` with unit tests of the pure functions (e.g. `event_accounting`, `incident_events_once`, `summarize`) so they run without infrastructure; keep cross-service checks `PENDING` unless the owner answers. Run `python tests/consistency/recovery/checks.py` against the smoke environment and record the output (stub-backed checks must say `stub`).
8. **Docs** (all are required deliverables; each must reflect what is actually implemented):
   - `docs/development/person2-handoff.md` (the final handoff the original brief demanded): endpoints, produced/consumed events per service, DB migrations (V1/V2 lists), env vars (`DB_URL, DB_USER, GP_DB_PASSWORD, POSTGRES_PORT, REDIS_HOST/PORT, KAFKA_BOOTSTRAP, EUREKA_ENABLED, OTLP_TRACES_ENDPOINT, HEARTBEAT_TIMEOUT_SEC, PROGRESS_MIN_INTERVAL_MS, RETENTION_DAYS, TELEMETRY_SILENT_AFTER_SEC, TELEMETRY_COOLDOWN_SEC, ESCALATION_AFTER_SEC, RECONCILIATION_*, GRID_URL, SESSION_URL, STATION_URL`), simulator commands, test results (with the commands), known issues, stubbed dependencies, remaining integration requirements for Person 1.
   - Update `docs/progress/person2-status.md` (task board P2-01..P2-18 states), `docs/progress/project-status.md`, `docs/progress/integration-status.md`, `CLAUDE.md` "Current implementation status".
   - `simulator/README.md`: replace "Status: not implemented" with real usage (`validate|plan|run|load`, `--metrics-port`, scenarios list, outputs `actions.ndjson`/`summary.json`/`topology.json`, determinism guarantee, time model).
   - `tests/chaos/README.md` (new; safety model, scenario table, how to read results), `tests/stubs` note, per-service `services/*/README.md` (replace "not implemented"), `tests/*/README.md` statuses.
   - New `docs/development/kafka-pipeline.md` (topics, keys, groups, retries/DLQ, outbox, idempotency, replay & offset reset, backpressure, ordering/event-time guard).
   - ADRs: 0016 (JDBC+Flyway, Boot 4 notes: Jackson 3, starter names, TC 2), 0017 (event-time guard + startup grace), amend ADR-0007 (advisory lock), fix `error-handling.md` rule 4, update `docs/services/*.md` where behaviour differs (Station startup grace; Metering partitions/ON CONFLICT; Incident systemic silence, V2 guard, two-observation, replay ledger), `docs/decisions/open-decisions.md` (resolve OD-01/02/03/07/13 with facts: JDK 25 + release 21 works; wrapper committed; Boot 4.0.9+Cloud 2025.1.4 runtime verified for Vehicle/Station/Metering/Incident incl. Eureka client + OTel starters booting with Eureka disabled; `confluent-kafka` chosen; Redis/Postgres port clashes), `docs/development/local-setup.md` (POSTGRES_PORT, p2-up/down, smoke, mvnw), `docs/experiments/*.md` ("how run" commands for chaos scenarios).
   - Run `python scripts/validate-contracts.py` (link check) after doc edits.
9. **CI** (`.github/workflows/ci.yml` is shared/Person 1-led: add jobs in a separate commit and tell the user): Java job (setup-java 21 temurin, `./mvnw -B -pl libs/gridpulse-test-support,libs/gridpulse-platform,services/vehicle-service,services/station-service,services/metering-service,services/incident-recovery-service -am verify`, needs Docker for Testcontainers - **unverified on GitHub runners**), Python job (`pip install -e simulator[dev]`, `pytest`). Action versions must be checked; do not claim CI green (nothing has run on GitHub).
10. **Final verification pass** (everything, from clean): stop all, `bash scripts/p2-up.sh --build --fast`, all module tests via `scripts/mvn-quiet.sh`, `pytest`, `python scripts/validate-contracts.py`, smoke test, then each chaos scenario. Record outcomes in `docs/progress/person2-status.md` with the exact commands and counts. Commit, push.
11. Produce the final report (section 12).

---------------------------------------------------------------------------------------------------

## 9. Known gaps / honest limitations (put these in the final report)

- **Person 1's services do not exist here**; all cross-service behaviour is verified against `tests/stubs/p1_stubs.py` only. The stub has no capacity algorithm (fixed 7.2 kW grant), proportional curtailment only, no allocation queue, no reservation TTL, no outbox, no transitions endpoint. INV-1/2/5/6 checks are therefore `stub`-verified or `PENDING`.
- Gateway/Eureka/React/Docker image builds for services do not exist (Dockerfiles are Person 2's SH-09 task: **not done**). Services run as local processes only.
- Eureka registration never exercised enabled. Resilience4j is used only for the Incident->owner HTTP client; Station/Metering/Vehicle make no outbound HTTP calls.
- No load/stress/soak numbers exist: none of the six experiments (docs/experiments) has been executed as an *experiment*; only the chaos/duplicate/out-of-order/consumer-resume scenarios above were run (and are not performance claims). Performance (k6) is Person 1's P1-16; soak runner P2-17 and the soak scenario (`simulator/scenarios/soak.json`) are not run.
- Kafka consumer-lag Prometheus metric availability is unverified (section 8 step 4).
- Vehicle "status" attribute from the kickoff brief not implemented (not in approved contract).
- Timing: restart-to-healthy of a service was observed at ~51 s on this laptop (JVM + script); do not quote it as a requirement.

---------------------------------------------------------------------------------------------------

## 10. Gotchas specific to the code (so you do not rediscover them)

- **Boot 4 / Jackson 3**: packages are `tools.jackson.databind.*` (`JsonNode.asString()` replaces `asText()`), annotations still `com.fasterxml.jackson.annotation`. Starters: `spring-boot-starter-webmvc`, `-jdbc`, `-flyway` (+`flyway-database-postgresql`), `-kafka`, `-validation`, `-actuator`, `-opentelemetry`, `-data-redis`, `-restclient`; test: `spring-boot-starter-webmvc-test` (`org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc`), `@MockitoBean/@MockitoSpyBean` from `org.springframework.test.context.bean.override.mockito`. Testcontainers 2: `testcontainers-postgresql`, `testcontainers-kafka`.
- `EventProcessor.process` runs dedupe + effect in ONE transaction; `OutboxWriter.write` has `Propagation.MANDATORY`; services call it inside `@Transactional`. Consumers must be idempotent via `processed_events(consumer,event_id)` AND state-guarded.
- DLQ topics are single-partition (`<topic>.dlq`, partition 0); the error handler retries 3x (200/400/800 ms) then dead-letters, `NonRetryableEventException` skips retries.
- Station: derived charger status is SQL (`DERIVED_STATUS`), never stored. Claims: `INSERT ... ON CONFLICT DO NOTHING` then re-select to classify the race (idempotent vs 409). Heartbeat endpoint: `requireStation` -> `touch` -> `setOnline(respectManual=true)`.
- Metering: `session_meter_state` is created ONLY by `charging.started`; readings arriving earlier are parked (stored) and the state is rebuilt on start. `ProgressEmitter` emits on first reading, when due (`progress-min-interval-ms`), or once when the target is reached.
- Incident: `IncidentService.apply` is called inside the EventProcessor transaction; detectors run on `@Scheduled`; `IncidentIT` drives detectors deterministically by back-dating SQL timestamps and calling the methods directly (scheduled intervals set to 1 h in the test).
- Simulator: plan is pure and hashed; `speed` never changes the plan; departure deadlines are mapped to wall clock (`clock.utc_at_sim`); telemetry only while the service reports CHARGING, bounded by granted kW; completion is never decided by the simulator.
- Event schemas/examples/catalog: `docs/contracts/event-catalog.md` tables were GENERATED from a generator that no longer exists (scratch space was cleaned). Treat the JSON Schemas as truth and edit catalog rows by hand; `python scripts/validate-contracts.py` fails if a schema type is missing from the catalog. `scripts/dev/gen_scenarios.py` regenerates the scenario files (`python scripts/dev/gen_scenarios.py .`; smoke.json/chaos.json are hand-made, not generated).

---------------------------------------------------------------------------------------------------

## 11. Original assignment (condensed so you have the acceptance bar)

Implement and test, for Person 2: Vehicle, Station, Metering, Incident & Recovery services; Python simulator (deterministic, scenarios: normal, peaks, spike, station outage, charger disconnection, grid capacity reduction, telemetry burst, recovery after failure; domain mode and high-load mode; simulated vs wall time; must not touch DBs; must not fabricate outcomes); Kafka pipeline (event ids, correlation/causation ids, schema versions, keys, groups, at-least-once, idempotency, retries, DLQ, poison messages, restart, offset recovery, replay without duplicate effects, outbox); chaos tooling (Station/Metering/Incident termination, consumer restart, temporary downstream unavailability, duplicate/delayed/out-of-order events, Allocation harness; explicit targets, confirmation for destructive actions, record start/end/duration, capture metrics, restore, validate recovery, machine-readable results); recovery/consistency helpers; standalone environment with Person 1 stubs; smoke test (10 steps); observability (metrics list, traces, correlation ids, Person 2 Grafana dashboards); documentation + a detailed Person 2 handoff.
**Complete only when**: all four services start independently, APIs follow contracts, migrations work, Kafka producers/consumers work, duplicates handled, Metering never double counts, incident detection/recovery works locally, simulator reproducible, services run against stubs, chaos scripts safe and testable, metrics/traces exposed, tests pass, handoff complete. Do **not** mark integration-dependent behaviour as verified before integration.

---------------------------------------------------------------------------------------------------

## 12. Final report format (when you finish)

Services implemented; simulator capabilities; Kafka topics and event flows; tests executed with exact commands and counts; chaos tests performed and their findings (including the Station restart bug and its fix); files modified; known limitations; dependencies requiring Person 1 integration; commands to run; whether `dev/person2` is ready for integration (honest: ready for *contract-level* integration with stubs; not verified against Person 1's real services).

---------------------------------------------------------------------------------------------------

## 13. Quick reference

- Health: `http://localhost:{8081,8082,8086,8087}/actuator/health`, metrics `/actuator/prometheus`.
- Stub APIs: `:8083` feeders/reservations, `:8085` sessions (both from `tests/stubs/p1_stubs.py`).
- Kafka topics (16, `infrastructure/kafka/topics.tsv`): `gridpulse.{vehicle,station,grid,allocation,session,incident}.events.v1`, `gridpulse.telemetry.raw.v1`, `gridpulse.metering.progress.v1`, each with `.dlq`.
- Consumer groups = service names (`station-service`, `metering-service`, `incident-recovery-service`). Lag: `docker exec gridpulse-kafka-1 /opt/kafka/bin/kafka-consumer-groups.sh --bootstrap-server kafka:19092 --describe --group metering-service` (set `MSYS_NO_PATHCONV=1` in Git Bash).
- DB per service on `localhost:${POSTGRES_PORT}`: `vehicle_db, station_db, metering_db, incident_db` (roles `gp_<svc>`, password `GP_DB_PASSWORD`). Inspect: `docker exec gridpulse-postgres-1 psql -U postgres -d metering_db -c '...'`.
- Evidence already committed: `docs/progress/evidence/p2-smoke-20261113T190517Z.json`.
