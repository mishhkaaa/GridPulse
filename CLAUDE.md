# CLAUDE.md - GridPulse persistent project memory

## Mission
GridPulse: fault-tolerant, event-driven microservices platform simulating EV charging with dynamic power allocation under shared grid capacity. Academic goal: demonstrate microservices, Kafka, resilience, observability and six reproducible experiments (load, spike, stress, soak, chaos, recovery/consistency). It is a simulation, not a real grid controller. Two developers; **you are probably working for one of them - check which**.

## Stack
Java 21 / Spring Boot 4.0.9 / Spring Cloud 2025.1.4 / Maven; PostgreSQL 17 (one server, DB+role per service); Redis (ephemeral only); Apache Kafka 4.2 KRaft; OpenTelemetry + Prometheus + Grafana + Tempo; React + TypeScript + Vite; Python simulator; Docker Compose; GitHub Actions. Runtime compatibility of the Spring set is **not yet verified** (task SH-02). Do not invent or bump versions; follow [ADR-0002](docs/decisions/0002-technology-baseline.md).

## Architecture summary
Seven business services + gateway (:8080) + Eureka (:8761). Ports 8081-8087 in the order: Vehicle, Station, Grid Capacity, Allocation, Charging Session, Metering, Incident & Recovery. Synchronous REST only for: Allocation->Grid `reserve`, Allocation->Station `claim`, Session->Grid `confirm` (+ Incident reconciliation via owner APIs). Everything else = Kafka events, **at-least-once + idempotent consumers**, transactional outbox. Flow: Session `charging.requested` -> Allocation (claim, reserve) -> `allocation.created` -> Session confirms -> CHARGING -> telemetry (simulator -> Kafka -> Metering) -> `meter.progress.updated` -> COMPLETED -> Grid/Station release.

## Ownership
- **Person 1:** Grid Capacity, Allocation, Charging Session, `libs/.../web`, gateway/Eureka lead, Grafana infra, React lead, CI lead, consistency + k6 tests.
- **Person 2:** Vehicle, Station, Metering, Incident & Recovery, simulator, `libs/.../messaging`, Compose, tracing lead, chaos/recovery/soak tooling.
- Shared components, leads and reviewers: [02-service-boundaries.md §4](docs/architecture/02-service-boundaries.md).

## Authoritative documents (read the relevant ones BEFORE coding)
| Topic | Path |
|---|---|
| Boundaries, authority | `docs/architecture/02-service-boundaries.md` |
| Communication, Kafka rules | `docs/architecture/03-communication-patterns.md` |
| Data ownership, DDL semantics | `docs/architecture/04-data-architecture.md` |
| **Invariants, reservation protocol, state machine, reconciliation** | `docs/architecture/05-consistency-and-transactions.md` |
| Resilience defaults | `docs/architecture/06-resilience-and-recovery.md` |
| REST contracts | `docs/contracts/openapi/*.yaml` (authoritative), `docs/contracts/api-catalog.md` |
| Event contracts | `docs/contracts/events/schemas/*.json` (authoritative), `docs/contracts/event-catalog.md` |
| Per-service spec | `docs/services/<service>.md` |
| Plans | `docs/development/person1-plan.md`, `person2-plan.md`, `roadmap.md` |
| Decisions / open questions | `docs/decisions/` |
| Experiments | `docs/experiments/` |
| Status | `docs/progress/` |

## Repository conventions
Monorepo: `services/<name>/` (independent Maven project, `spring.application.name` = dir name), `libs/gridpulse-platform` (infrastructure-only), `infrastructure/`, `simulator/`, `frontend/`, `tests/`. JSON `camelCase`; UUIDs; UTC timestamps; kW/kWh/percent/`...Sec` suffixes; `/api/v1` paths; errors are RFC 9457 problem+json with stable `code`. Conventional Commits with service scope. Branches: `feature/*` from `main`, PRs, 1 review from the other developer.

## Contract rules
Contract-first. Never change an OpenAPI file, event schema, topic list, enum, state machine or invariant without following [contract-change-policy](docs/contracts/contract-change-policy.md) (separate PR, other developer's approval, `python scripts/validate-contracts.py` green). Event schemas are the source for the event catalog tables.

## Non-negotiable invariants (docs/architecture/05)
INV-1 committed power per feeder <= capacity at every committed state; INV-2 one active reservation per session; INV-3 one active claim per charger/session; INV-4 CHARGING only after a confirmed reservation; INV-5 only allowed session transitions; INV-6 one open session per vehicle; INV-7 accepted requests never lost; INV-8 idempotent event processing; INV-9 on doubt do not allocate.

## Instructions for coding agents
1. Read the relevant architecture and contract documents before implementing.
2. Respect service ownership; work only in the owner's tree unless the user says otherwise.
3. Do not silently change API or event contracts.
4. No cross-service database access (each service has one DataSource, its own DB/role). No shared tables, no cross-DB foreign keys.
5. Do not bypass grid capacity reservation rules: only Grid Capacity commits capacity; Allocation proposes; Redis is never authoritative.
6. Do not claim tests passed unless you executed them and saw the output; say which command you ran.
7. Update `docs/progress/*` after meaningful changes.
8. Record major architectural changes as ADRs (append-only).
9. Do not modify the other developer's work without authorization.
10. Keep documentation synchronized with implemented behaviour; fix the doc or the code in the same PR.
Also: never commit secrets, never force-push or delete branches, never push or commit unless the user asks, no shared domain-model library, no new infrastructure (Kubernetes, mesh, Collector) without an ADR, no placeholder boilerplate.

## Testing requirements
Concurrency, idempotency, failure-injection, crash-recovery and schema-conformance tests per [testing-strategy](docs/development/testing-strategy.md). Testcontainers for PostgreSQL/Kafka/Redis. Allocation algorithm is a pure function. Time is injected.

## Current implementation status
- **Rubric sprint (2026-11-24, ADR-0020):** gateway JWT authentication (Spring Security, BCrypt login, OPERATOR/ADMIN, 401/403) replaces ADR-0011; every client authenticates (`tests/common/gwauth.py`, simulator `gwauth.py`, frontend login). GridPulse runs on **Minikube** (`infrastructure/kubernetes/`, `scripts/k8s-*.sh`, `tests/k8s/`): smoke 63/63, resilience 30/30, real workflow PASS, trace across 7 services. Evidence: [EVALUATION-RUBRIC](docs/final/EVALUATION-RUBRIC.md). Credentials come from `.env` (`GRIDPULSE_*`), never commit them. Performance numbers predate authentication; soak NOT RUN; CI NOT VERIFIED; Grafana was not re-validated on Kubernetes (memory).
- All seven services, Eureka, the gateway, the React control center and the simulator exist and run together on **real** services (no stubs). Boot 4.0.9 for all nine Java modules (ADR-0019). The real 12-step workflow, idempotency, DLQ, gateway and trace checks pass; chaos kills of Grid/Allocation/Session pass with INV-1..9 verified from the databases. See [PROJECT-COMPLETION-REPORT](docs/final/PROJECT-COMPLETION-REPORT.md) for the evidence and the acceptance matrix.
- **Not verified:** Docker Compose full stack (config only), GitHub Actions (never observed), the soak experiment (not run), clean before/after performance numbers. Three chaos scenarios fail on harness assumptions (see report section 12).
- Resume file for the next session: [docs/progress/final-completion-status.md](docs/progress/final-completion-status.md). Start the stack with `bash scripts/stack-up.sh --build --fast --gateway`; Docker CLI must be on PATH; `.env` needs `POSTGRES_PORT=5433`, `REDIS_PORT=6380` on the author's machine.

## Development workflow
`cp .env.example .env` -> `bash scripts/infra-up.sh [obs]` -> run only the services you need -> tests -> update docs/status -> PR. Machine notes: Windows + Git Bash; Java 25 installed (target 21); Maven not installed (plan: Maven Wrapper); Redis port may need `REDIS_PORT=6380`. Mocks: Prism from OpenAPI, example event JSON from `docs/contracts/events/examples`.

## How to continue safely
1. `git status` / `git log` first; read `docs/progress/` and `docs/decisions/open-decisions.md`.
2. Find your task ID in the owner's plan; read its service doc and contracts; implement against contracts.
3. Run validation (`python scripts/validate-contracts.py`) and the service's tests; report real results.
4. Update status files; open a PR; do not push unless asked.
