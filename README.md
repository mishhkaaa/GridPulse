# GridPulse

**A fault-tolerant, event-driven microservices platform for real-time EV charging and smart-grid load management** - a simulation and distributed-systems experimentation platform built by two CS students. It is a simulation, not a real grid controller.

EV charging demand fluctuates while stations share limited feeder/transformer capacity. GridPulse allocates charging power per session from vehicle needs, deadlines, charger limits and grid capacity, and keeps doing so correctly while services crash, messages are duplicated and load spikes.

> **Status: PARTIALLY COMPLETE** - the full system runs end to end on real services; see the verified results, the acceptance matrix and what is still open in [docs/final/PROJECT-COMPLETION-REPORT.md](docs/final/PROJECT-COMPLETION-REPORT.md) and the resume file [docs/progress/final-completion-status.md](docs/progress/final-completion-status.md). A 15-20 minute walkthrough is in [docs/final/DEMO-GUIDE.md](docs/final/DEMO-GUIDE.md).

## What is here

| Part | What | Where |
|---|---|---|
| 7 business services | Vehicle 8081, Station 8082, Grid Capacity 8083, Allocation 8084, Charging Session 8085, Metering 8086, Incident & Recovery 8087 (Spring Boot 4.0.9, Java 21) | `services/` |
| API gateway + discovery | Spring Cloud Gateway :8080 (correlation id, rate limit, circuit breakers, problem+json), Eureka :8761 | `infrastructure/api-gateway`, `infrastructure/discovery-server` |
| Messaging | Apache Kafka 4.2 (KRaft), transactional outbox, at-least-once + idempotent consumers, dead-letter topics | `infrastructure/kafka`, `libs/gridpulse-platform` |
| Data | PostgreSQL 17 (one DB + role per service), Redis (ephemeral only) | `infrastructure/database` |
| Observability | OpenTelemetry -> Tempo, Prometheus, 4 Grafana dashboards | `infrastructure/observability` |
| Simulator | Python domain simulator + a local control API | `simulator/` |
| Control center | React + TypeScript + Vite, 8 screens, talks only to the gateway | `frontend/` |
| Tests and experiments | integration, consistency (INV-1..9), chaos, load/spike/stress/soak | `tests/`, `docs/experiments/` |

Only three synchronous business calls exist (Allocation -> Grid `reserve`, Allocation -> Station `claim`, Session -> Grid `confirm`); everything else is Kafka events. Capacity is only ever committed by the Grid Capacity Service (invariant INV-1). Architecture: [docs/architecture/](docs/architecture/01-system-overview.md).

## Run it

Prerequisites: Docker Desktop (running), Java 21+ (JDK 25 works with `--release 21`), Python 3.11+, Node 22+ for the frontend. Windows + Git Bash is the tested environment. Copy the environment file once: `cp .env.example .env`; on a machine where 5432/6379 are taken set `POSTGRES_PORT=5433` / `REDIS_PORT=6380` in `.env`.

```bash
# A. Development / test mode: infrastructure in Docker, services as local processes (what the tests use)
bash scripts/infra-up.sh                          # PostgreSQL (7 DBs), Redis, Kafka (16 topics)
bash scripts/infra-up.sh obs                      # Prometheus, Tempo, Grafana (http://localhost:3000)
bash scripts/stack-up.sh --build --fast --gateway # builds all modules, starts 7 services + Eureka + gateway (allow 2-3 min)
python tests/integration/real_flow.py             # the 12-step charging workflow on the REAL services
cd frontend && npm ci && npm run dev              # control center on http://localhost:5173 (proxies /api to the gateway)
python -m gridpulse_sim.control                   # (from simulator/) simulation control API for the UI, port 8099
bash scripts/stack-down.sh                        # stop the local processes

# B. Containers: everything in Docker Compose
bash scripts/compose-up.sh full --build           # UI http://localhost:5173, gateway :8080, Eureka :8761, Grafana :3000
bash scripts/compose-up.sh down                   # safe shutdown: removes containers, KEEPS all data volumes

# C. Kubernetes (Minikube, namespace gridpulse) - the evaluation deployment
bash scripts/k8s-up.sh --build                    # Minikube (docker driver) + images + manifests; first start is slow (image pulls)
bash scripts/k8s-smoke.sh                         # deployment, database isolation, security, sync+async communication
python tests/k8s/resilience.py                    # Allocation outage + Pod self-healing
kubectl -n gridpulse port-forward svc/api-gateway 8080:8080   # and svc/frontend 5173:80; nothing else is exposed
bash scripts/k8s-down.sh                          # stop (data kept)
```
**Authentication (ADR-0020):** every request through the gateway needs a bearer token from `POST /api/v1/auth/login`. Development accounts are provisioned from `.env` (`GRIDPULSE_OPERATOR_PASSWORD`, `GRIDPULSE_ADMIN_PASSWORD`, `GRIDPULSE_JWT_SECRET`; see `.env.example`); the UI shows a login page and the test/simulator tools log in themselves. Rubric evidence and demo: [docs/final/EVALUATION-RUBRIC.md](docs/final/EVALUATION-RUBRIC.md), [docs/final/RUBRIC-DEMO-GUIDE.md](docs/final/RUBRIC-DEMO-GUIDE.md). Kubernetes details: [infrastructure/kubernetes/README.md](infrastructure/kubernetes/README.md).
Details, port overrides and troubleshooting: [docs/development/real-stack-runbook.md](docs/development/real-stack-runbook.md), [docs/development/local-setup.md](docs/development/local-setup.md).

## Verify it

```bash
./mvnw -B verify                                  # all 9 Java modules, Testcontainers needed
python scripts/validate-contracts.py              # schemas, examples, OpenAPI, scenarios, doc links
python -m pytest -q simulator/tests               # simulator + control API
cd frontend && npm run lint && npm run typecheck && npm test && npm run build
python tests/integration/real_flow.py             # needs the stack from mode A
python tests/integration/real_idempotency.py      # duplicate deliveries change nothing (INV-8)
python tests/integration/real_dlq.py              # poison messages are dead-lettered, partitions do not block
python tests/integration/real_gateway.py          # discovery + gateway behaviour
python tests/integration/real_trace.py            # one trace across services and Kafka (needs obs)
bash tests/chaos/run_real_suite.sh                # chaos scenarios on the real stack (destructive, isolated local stack only)
python tests/performance/load.py --help           # load / spike / stress driver
```
Never claim a test passed unless you ran it; evidence files live in [docs/progress/evidence/](docs/progress/evidence/).

## Navigation

| I want to... | Go to |
|---|---|
| understand the system | [docs/architecture/](docs/architecture/01-system-overview.md) (01 -> 05) |
| see what is done and what is not | [PROJECT-COMPLETION-REPORT](docs/final/PROJECT-COMPLETION-REPORT.md), [final-completion-status](docs/progress/final-completion-status.md) |
| demo it | [DEMO-GUIDE](docs/final/DEMO-GUIDE.md) |
| implement or change a service | [docs/services/](docs/services/README.md) + [OpenAPI](docs/contracts/openapi/) + [event catalog](docs/contracts/event-catalog.md) |
| know the safety rules | [docs/architecture/05-consistency-and-transactions.md](docs/architecture/05-consistency-and-transactions.md) |
| change a contract | [contract-change-policy](docs/contracts/contract-change-policy.md) |
| run experiments | [docs/experiments/](docs/experiments/results-template.md) |
| see decisions and open questions | [docs/decisions/](docs/decisions/README.md), [open-decisions](docs/decisions/open-decisions.md) |
| guide an AI coding agent | [CLAUDE.md](CLAUDE.md) |

## Repository layout
```
docs/            architecture, contracts (OpenAPI, event schemas), services, decisions, development, experiments, progress, final
services/        7 business microservices (one directory each; all in the root Maven build)
libs/            gridpulse-platform: infrastructure-only shared code (no domain model)
infrastructure/  api-gateway, discovery-server, docker (compose), observability, kafka, database
simulator/       Python domain simulator + control API
frontend/        React control center
tests/           integration, consistency, chaos, performance
scripts/         stack-up/down, compose-up, infra-up/down, contract and dashboard validators
```

## Team and ownership
Two developers; ownership and review rules are in [docs/architecture/02-service-boundaries.md](docs/architecture/02-service-boundaries.md) and [CONTRIBUTING.md](CONTRIBUTING.md). Conventional Commits with the service as scope; `feature/*` branches, one review from the other developer.
