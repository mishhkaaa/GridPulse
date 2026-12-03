# GridPulse - Codebase Position (post-merge snapshot)

> **HISTORICAL SNAPSHOT - superseded.** The current state of the whole project is in [docs/final/PROJECT-COMPLETION-REPORT.md](../final/PROJECT-COMPLETION-REPORT.md) and [final-completion-status.md](final-completion-status.md). This file is kept as a record of how the project looked on the date it describes; statements below about missing services, stubs, unavailable Boot 4.0.9 or unwritten components are **no longer true**.


_Snapshot of `main` at commit `3a0abc1` (merge of `dev/person2` and `feature/p1-grid-allocation-session-core`). Written 2026-11-18._

**How to read the evidence labels used throughout**

| Label | Meaning |
|---|---|
| **RAN** | I executed the command in this engagement and saw the result. |
| **REPORTED** | Stated in a status/handoff file by another author or session (Person 1, or a later Person 2 session). I have **not** re-run it. |
| **NOT RUN** | Written but never executed. |
| **STUB** | Verified only against `tests/stubs/p1_stubs.py`, which is contract-compliant but contains none of Person 1's real logic. |

Nothing in this document is a performance claim. No load, spike, stress or soak experiment has been executed.

---

## 1. Executive summary

- The repository contains the **complete architecture/contract baseline**, **all seven business services** in code, a **Python simulator**, **chaos and recovery tooling**, and **shared infrastructure** (Compose, Kafka topics, observability config).
- Person 2's four services, shared libraries and simulator are **built and tested** (RAN) and have been exercised end to end **against stubs** of Person 1's services.
- Person 1's three services (Grid Capacity, Allocation, Charging Session) are **implemented but largely unverified**: only two pure unit suites were run, by their author (REPORTED). Their Testcontainers integration tests have **never been executed**.
- **The two halves have never run together.** The merge of the two branches was conflict-free at the file level, but that proves nothing about runtime compatibility.
- **Biggest structural risk: Person 1's services use a different technology stack** from the rest of the repository (Spring Boot 3.4.1 / JPA / Spring Cloud 2023.0.3 / Testcontainers 1.20.4 versus Boot 4.0.9 / JDBC / Cloud 2025.1.4 / Testcontainers 2.0.5), they are **not part of the root Maven build**, and they do not use `libs/gridpulse-platform`. Details in section 6.
- Not built at all: API Gateway, Eureka server, React dashboard, and Person 1's Grafana dashboards/k6 workloads/consistency checkers.

---

## 2. Repository map

```
AGENTS.md, CLAUDE.md, CONTRIBUTING.md, README.md   agent rules, project memory, workflow
pom.xml, mvnw, mvnw.cmd, .mvn/                     root Maven AGGREGATOR (Person 2 modules only) + wrapper (3.9.16)
docs/
  architecture/01..09      system design (authoritative: 05 = invariants, reservation protocol, state machine)
  contracts/openapi/       8 OpenAPI 3.1 files   |  contracts/events/{schemas,examples}  23 event types
  contracts/simulator/     scenario + run-summary JSON Schemas
  services/                7 service specs       |  decisions/  ADR-0001..0018 + open-decisions.md
  development/             plans, workflow, roadmap, risks, testing strategy, local setup
  experiments/             6 experiment designs + results template
  progress/                status files, handoffs (CODEX-HANDOFF, person1-handoff), evidence/*.json, this file
libs/
  gridpulse-platform       messaging (Person 2) + web (provisional, Person 1 owns)
  gridpulse-test-support   Testcontainers singletons, SchemaAssertions, fixtures, KafkaTestClient
services/                  vehicle, station, metering, incident-recovery (P2) | grid-capacity, allocation, charging-session (P1)
simulator/                 gridpulse_sim package, 12 scenario files, 54+ pytest tests
infrastructure/            docker/ (compose), kafka/ (topics.tsv), database/ (init), observability/ (prometheus, tempo, grafana)
                           api-gateway/ and discovery-server/ contain only a README
tests/                     stubs/, integration/ (smoke), chaos/, consistency/recovery/, performance/soak/, contract/ (README only)
scripts/                   infra-up/down, p2-up/down, kafka-reset-offsets, mvn-quiet, validate-contracts, dev/ generators
frontend/                  README only
.github/workflows/ci.yml   contracts job + Person 2 Java + Person 2 Python jobs (never run on GitHub)
```

Size: 456 tracked files, 37 commits on `main`.

---

## 3. Architecture as actually built

### 3.1 Service inventory

| Service | Port | Owner | Stack in code | Main / test classes | Migrations |
|---|---|---|---|---|---|
| Vehicle | 8081 | P2 | Boot 4.0.9, JDBC | 4 / 1 | V1 |
| Station | 8082 | P2 | Boot 4.0.9, JDBC, Redis | 8 / 1 | V1 |
| Grid Capacity | 8083 | P1 | **Boot 3.4.1, JPA** | 30 / 1 | V1 |
| Allocation | 8084 | P1 | **Boot 3.4.1, JPA, Resilience4j** | 34 / 1 | V1 |
| Charging Session | 8085 | P1 | **Boot 3.4.1, JPA, Resilience4j** | 29 / 2 | V1 |
| Metering | 8086 | P2 | Boot 4.0.9, JDBC, Redis | 11 / 2 | V1 |
| Incident & Recovery | 8087 | P2 | Boot 4.0.9, JDBC, Resilience4j | 15 / 4 | V1, V2 |

(Class counts are `.java` files under `src/main` / `src/test`; several Person 2 test files hold many test methods.)

### 3.2 Communication, as implemented
- **Synchronous REST** only for the three documented business calls (Allocation->Grid reserve, Allocation->Station claim, Session->Grid confirm) plus Incident reconciliation through owner APIs.
- **Kafka**: 16 topics (8 streams + `.dlq` each) created by `kafka-init` from `infrastructure/kafka/topics.tsv`; JSON envelope; per-aggregate keys; at-least-once with idempotent consumers.
- **Transactional outbox**: Person 2 services use the shared library; Person 1 services each carry an **inline** `OutboxEvent` entity and relay scheduler (REPORTED; they plan to migrate later).
- **Persistence**: one PostgreSQL server, one database and role per service (isolation verified in the foundation phase: `gp_session` refused on `grid_db`). Redis is used only by Station (heartbeats) and Metering (feeder load) and is never authoritative.

### 3.3 Invariants and where they are enforced

| Invariant | Enforced in | Evidence |
|---|---|---|
| INV-1 committed power <= capacity | Grid: row lock + counter + CHECK (P1) | design + code; concurrency tests **NOT RUN** |
| INV-2 one active reservation per session | Grid partial unique index (P1) | **NOT RUN** |
| INV-3 one active claim per charger/session | Station partial unique indexes (P2) | **RAN**: 30-way concurrent claim test, one winner |
| INV-4/5 session transitions | Session state machine (P1) | 34 unit tests REPORTED |
| INV-6 one open session per vehicle | Session partial unique index (P1) | integration test **NOT RUN** |
| INV-7 accepted requests not lost | Session TX + outbox (P1) | **NOT RUN** |
| INV-8 idempotent events | `processed_events` + state guards (both) | P2 **RAN** (duplicate-delivery, concurrent tests); P1 not run |
| INV-9 fail safe | Allocation circuit breaker/retry fallbacks (P1) | **NOT RUN** |

---

## 4. Person 2 components (detail)

### 4.1 Shared libraries
**`libs/gridpulse-platform`** - `messaging`: `EventEnvelope/EventCodec`, `OutboxWriter` (requires an active transaction), `OutboxRelay` (polling; transaction-level advisory lock so only one relay publishes -> strict per-key order; ADR-0018), `EventProcessor` (dedupe + effect in one transaction), `DlqPublisher` + Kafka error handler (3 retries, then `<topic>.dlq`; non-retryable skips retries), `RetentionJobs`. `web` (provisional): RFC 9457 problem+json handler with stable codes, correlation-id filter, `IdempotencyStore`. **16 integration tests RAN and passed** (messaging 9, web 7).
**`libs/gridpulse-test-support`** - shared Testcontainers (Postgres 17.11, Kafka 4.2.2, Redis 8.6.8), `SchemaAssertions` (validates produced events against the repo JSON Schemas), `EventFixtures`, `KafkaTestClient`.

### 4.2 Vehicle Service
CRUD per OpenAPI with `Idempotency-Key`, optimistic locking (409 on stale version), unique registration number, `vehicle.registered/updated` via outbox. **10 tests RAN, passed.** Not implemented: a "status" attribute (not in the approved contract).

### 4.3 Station Service
Station/charger registry; charger status is **derived in SQL** (never stored); exclusive claims (HELD with TTL -> CONFIRMED on `charging.started` -> RELEASED on terminal session events/TTL); Redis heartbeat detector with **startup grace** (added after the station-kill experiment found real false-OFFLINE behaviour after a restart); fault/recover and manual online/offline; consumes session and incident events (`TELEMETRY_SILENT` only). Tests: 15 RAN by me; a later session reports 16 (REPORTED) after fixing a rollback-only-transaction defect with unknown chargers.

### 4.4 Metering Service
Batch Kafka ingest into **daily-partitioned** `meter_readings` (`ON CONFLICT DO NOTHING`); energy is **cumulative** so delivered = `MAX`, never `SUM` (redelivery cannot double count); out-of-order safe (latest follows highest `seq`); readings before `charging.started` are parked and rebuilt; per-reading DLQ for invalid data; rate-limited `meter.progress.updated`; Redis feeder load with PostgreSQL fallback marked `stale`. **18 tests RAN** (7 unit + 11 integration incl. consumer restart).

### 4.5 Incident & Recovery Service
DB-enforced incident deduplication, state machine (OPEN/MITIGATING/RESOLVED), event rules (station/charger/capacity/session), telemetry-silence detector with a systemic-silence guard, escalation, **event-time** timestamps and a stale-event guard (V2), reconciliation R1-R5 through an `OwnerApi` HTTP client (timeouts, one retry, circuit breaker, repair only on second observation, R4 never auto-repaired, single running run), DLQ listing and replay with a ledger. **42 tests RAN** (8 rules, 10 HTTP-client, 24 integration).

### 4.6 Simulator (`simulator/`)
Pure seeded plan generator (`actionPlanSha256` identical across processes for the same scenario+seed - RAN), schema + semantic validation, physics with energy conservation, simulated-vs-wall clock mapping, domain runner that **learns outcomes from the services and never fabricates them**, Kafka telemetry producer, high-load mode (telemetry/request bursts), Prometheus endpoint (`--metrics-port`), 12 scenario files (the 8 required + soak + smoke + chaos + normal variants). **54 pytest tests RAN** (57 incl. recovery helpers REPORTED).

### 4.7 Stubs, smoke test, chaos, recovery helpers
- `tests/stubs/p1_stubs.py` stands in for Grid (:8083) and Session (:8085); allocation uses the **real Station claim API**; every emitted event is validated against the JSON Schemas. It has no capacity algorithm (fixed 7.2 kW grant).
- `tests/integration/p2_smoke.py`: 32 checks. **RAN: 32/32 PASS** (evidence `docs/progress/evidence/p2-smoke-20261113T190517Z.json`). Later repeat runs recorded in `person2-status.md` show **31/32** because of two pre-existing synthetic incidents (REPORTED).
- `tests/chaos/chaos.py`: explicit target registry, kills only a process that matches both the artefact command line and the listening port, `--confirm-destructive`/`--allow-infra` gates, dry-run, JSON results. Scenarios and outcomes:

| Scenario | Outcome | Label |
|---|---|---|
| consumer-resume | pass; 3000 messages, 0 lost, bounded redelivery | RAN (and re-run REPORTED with a stronger crash precondition) |
| out-of-order | pass | RAN |
| duplicate-delivery | pass (540 duplicates absorbed; counters rose) | RAN |
| station-kill | first run **found a real bug** (false OFFLINE after restart); fixed; re-run 7/7 | bug RAN; re-run REPORTED |
| metering-kill | 17/17 | REPORTED |
| incident-kill | 6/6; event-time recovery 9.776 s vs 9.8 s | REPORTED |
| kafka-pause | 4/4; 38 acknowledged writes -> 38 events | REPORTED |
| allocation-harness | PENDING by design (needs real Allocation) | - |

- `tests/consistency/recovery/checks.py` returns PASS / FAIL / **PENDING** with `verified_against` (real | stub | p2 | kafka); P1 invariants stay PENDING unless the owner answers.
- `tests/performance/soak/` (runner + trend analysis, REPORTED); no soak has been run.

### 4.8 Observability and deployment assets
- Compose profiles `infra`, `obs`, and `apps` (Dockerfiles exist for the four Person 2 services; **apps profile build not re-run by me**). Prometheus static scrape config, Tempo OTLP, Grafana datasource provisioning, two Person 2 dashboards (`gp-kafka-events.json`, `gp-resilience-chaos.json`).
- RAN in the foundation phase: infra/obs containers start, 7 DBs + roles, 16 topics, Grafana datasources. REPORTED later: Prometheus scrapes Person 2 targets, a Tempo trace spanning Station HTTP and Incident Kafka consumption with a matching outbox `traceparent`, dashboards provisioned. **Visual dashboard rendering is unverified.**

---

## 5. Person 1 components (as delivered, from the merged branch)

Source of the facts below: `docs/progress/person1-handoff.md`, `person1-status.md` and my inspection of the code layout. I did not run any Person 1 code.

- **Grid Capacity**: feeders + reservations, `FOR UPDATE` row lock, grant = min(requested, available), idempotent on `requestId`, confirm re-checks expiry, curtailment (reduce to `minKw`, then release lowest priority), expiry sweeper, audit endpoint, outbox relay, consumes terminal session events. Tests: `ReservationProtocolTest` (TC-G-01..09) written, **NOT RUN**.
- **Allocation**: pure `deadline-weighted-1` algorithm (15 unit tests REPORTED passing), orchestration claim->reserve->decision, Resilience4j breaker/retry with fail-safe rejection, deterministic `allocationId` (UUIDv5), waiting queue re-evaluated on capacity/station events and a 10 s tick, read models, abort of older attempts, policy API. Integration tests **NOT RUN / not written**.
- **Charging Session**: 8-state machine with an exhaustive transition table (34 unit tests REPORTED passing), INV-6 via partial unique index, outbox, consumers for allocation/grid/station/metering events, confirm step with breaker/retry, schedulers (re-drive RESERVED, pause grace/timeout, departure deadline). `SessionIntegrationTest` **NOT RUN**.
- **Not started by Person 1** (per their status): invariant checkers (P1-14), Allocation Grafana dashboard, k6 experiments 1-3, contract/DB-isolation tests, gateway, Eureka, React dashboard, CI ownership items.

---

## 6. Integration risks and discrepancies (action items)

| # | Finding | Impact | Suggested owner / action |
|---|---|---|---|
| 1 | **Version split.** P1: Boot 3.4.1, Cloud 2023.0.3, JPA, Testcontainers 1.20.4, Java 21. Rest of repo: Boot 4.0.9, Cloud 2025.1.4, JDBC, Testcontainers 2.0.5. | Two dependency universes; shared libs (`gridpulse-platform` is Boot 4 / Jackson 3) **cannot be used by P1 services as they are**. | Decide: migrate P1 to Boot 4.0.9 (matches ADR-0002) or amend ADR-0002 and the P2 stack. Needs both developers. |
| 2 | **P1's claim that "Boot 4.0.9 does not exist" is incorrect.** I re-checked on 2026-11-18: `spring-boot-starter-parent-4.0.9.pom` returns HTTP 200 on Maven Central, and four services already run on it (RAN). | Removes the stated reason for the split. | Correct `person1-handoff.md` and ADR notes. |
| 3 | **Build wiring.** Root `pom.xml` lists only Person 2 modules; P1 services use their own parent and a service-local `mvnw.cmd` / a hard-coded Maven path in their handoff. | CI and `./mvnw` do not build or test P1 services. | Add P1 modules to the aggregator after item 1 is decided; add a CI job. |
| 4 | **P1 integration tests never executed** (Grid concurrency TC-G-01..09, Session integration). | The central safety claim (INV-1 under concurrency) is unproven. | Person 1: run them (Docker is available) before anything else. |
| 5 | **Outbox duplication.** P1 has inline outbox entities/relays; P2 has the shared library (advisory lock). Wire format of the event envelope in P1 is **unverified against the JSON Schemas**. | A schema mismatch would silently break consumers (they dead-letter non-conforming events). | Add `SchemaAssertions` checks to P1 publisher tests; first cross-run: Session/Allocation events through Station/Metering/Incident consumers. |
| 6 | **Schema gap acknowledged by P1:** `allocation.created` has no `attempt` field in the contract; P1 defaults it to 1. | Re-attempt handling may be wrong. | Contract change PR (additive optional field), reviewed by both. |
| 7 | **Idempotency-Key** persistence on `POST /feeders` and `POST /sessions` is incomplete (REPORTED by P1); only natural keys protect duplicates. | Contract says same key + same body returns the original response. | Person 1. |
| 8 | **Port clashes on this machine:** native Windows Postgres owns 5432 and another project's Redis owns 6379. P2 uses `POSTGRES_PORT=5433`, `REDIS_PORT=6380`; P1 services default to 5432. | P1 services will fail to authenticate unless `POSTGRES_PORT` is set. | Document in local setup (partly done); set in P1 run commands. |
| 9 | **Station claim contract in use by Allocation:** Allocation calls `POST /chargers/{id}/claims`; first contact with the real Station Service has not happened. | Contract drift is likely to surface here first. | Run Allocation against real Station + Vehicle events. |
| 10 | **CI has never run on GitHub**; Testcontainers on hosted runners unverified. | No automated gate exists in practice. | Push a PR and observe; do not claim green until seen. |
| 11 | Eureka client is on the classpath but **disabled** everywhere; no Eureka server or gateway exists. | Service discovery, gateway routing and `lb://` calls untested. | Person 1 (SH-04); services currently use direct URLs. |
| 12 | `docs/progress/project-status.md` and `integration-status.md` still contain historical "nothing exists" tables beneath newer notes. | Misleading to a new reader. | Rewrite after the first joint run. |

---

## 7. Verification matrix

| Area | State |
|---|---|
| Contract validation (`python scripts/validate-contracts.py`) | RAN after the merge: OK (23 event schemas/examples, 8 OpenAPI specs, 12 scenario files, 402 relative links) |
| Platform lib / Vehicle / Station / Metering / Incident tests | RAN (16 / 10 / 15 / 18 / 42); later runs REPORTED |
| Simulator tests | RAN (54) |
| P2 end-to-end smoke vs stubs | RAN 32/32; later reruns 31/32 (REPORTED, known synthetic incidents) |
| Chaos scenarios | see 4.7 |
| P1 unit tests (algorithm 15, state machine 34) | REPORTED |
| P1 integration tests | NOT RUN |
| **P1 + P2 together** | **Never run** |
| Gateway, Eureka registration, React UI | Do not exist / never enabled |
| Load, spike, stress, soak experiments | Designed only; **no measurements exist** |
| GitHub Actions | Never executed |
| Tracing across the whole flow, Grafana rendering | Partially REPORTED; rendering unverified |

---

## 8. How to run what exists

```bash
cp .env.example .env     # then set POSTGRES_PORT=5433 and REDIS_PORT=6380 on this machine
bash scripts/infra-up.sh [obs]
bash scripts/p2-up.sh --build --fast       # 4 P2 services + P1 STUBS (:8083/:8085)
python tests/integration/p2_smoke.py       # standalone smoke
python tests/chaos/chaos.py list           # destructive scenarios need --confirm-destructive
bash scripts/p2-down.sh
python scripts/validate-contracts.py
cd simulator && python -m pytest -q tests
scripts/mvn-quiet.sh services/<svc> verify   # P2 modules; stop services first (Windows jar lock)
```
Running Person 1's real services instead of the stubs: start them per `person1-handoff.md`, use `p2-up.sh --no-stubs`, and pass `--p1-real` to chaos/recovery tooling so reports say "real". Expect to fix integration defects at first contact (section 6).

---

## 9. Recommended next steps (priority order)

1. **Both developers: resolve the version split** (section 6, items 1-3). Everything else depends on one build and one library set.
2. **Person 1: run the Testcontainers suites** (Grid TC-G-01..09, Session integration) and record real results.
3. **First joint run** (P1 real + P2 real, simulator driving): fix envelope/contract mismatches; add schema assertions to P1 publishers; re-run smoke with `--no-stubs` and chaos with `--p1-real`.
4. **Replace stub-backed PENDING checks** with real ones (INV-1/2/5/6) and run the Allocation kill/restart harness.
5. **Gateway + Eureka**, then enable Eureka in services and route via `/api/v1`.
6. **Push a PR to exercise CI** and fix whatever the hosted runner reveals.
7. **Run Experiments 1-4** (load, spike, stress, soak) on the integrated stack; only then write measured results.
8. **React dashboard** and Person 1's Grafana dashboard/k6 workloads.
9. **Clean up status docs** (item 12) and record the version-split decision as an ADR.
