# GridPulse

**A fault-tolerant, event-driven microservices platform for real-time EV charging and smart-grid load management** - a simulation and distributed-systems experimentation platform built by two CS students. It is not a real grid controller.

EV charging demand fluctuates while stations share limited feeder/transformer capacity. GridPulse allocates charging power per session from vehicle needs, deadlines, charger limits and grid capacity - and must stay **correct and observable under concurrency, duplicate events, crashes and capacity cuts**. The central guarantee: *committed power on a feeder never exceeds its limit.*

> **Status: architecture, contracts and shared infrastructure are done; no service code exists yet.** See [docs/progress/project-status.md](docs/progress/project-status.md) for exactly what has been verified.

## Objectives
Microservices with independent deployment, polyglot persistence (PostgreSQL + Redis), Kafka event-driven communication with at-least-once + idempotency, gateway + service discovery, distributed tracing, resilience patterns, high-concurrency processing, a Python simulator, Grafana observability, and six reproducible experiments (load, spike, stress, soak, chaos, recovery/consistency).

## Architecture in one picture
Seven business services (Vehicle, Station, **Grid Capacity**, Allocation, Charging Session, Metering, Incident & Recovery) + API Gateway + Eureka. Only three synchronous business calls exist (reserve, claim, confirm); everything else is Kafka. Full diagrams: [docs/architecture/01-system-overview.md](docs/architecture/01-system-overview.md).

| Service | Owner | Port |
|---|---|---|
| Vehicle | Person 2 | 8081 |
| Station | Person 2 | 8082 |
| Grid Capacity | Person 1 | 8083 |
| Allocation | Person 1 | 8084 |
| Charging Session | Person 1 | 8085 |
| Metering | Person 2 | 8086 |
| Incident & Recovery | Person 2 | 8087 |
| API Gateway / Eureka | Person 1 (leads) | 8080 / 8761 |

Stack: Java 21, Spring Boot 4.0.9, Spring Cloud 2025.1.4, Maven, PostgreSQL 17, Redis, Apache Kafka 4.2 (KRaft), OpenTelemetry/Prometheus/Grafana/Tempo, React + TypeScript + Vite, Python simulator, Docker Compose, GitHub Actions. Rationale and verification status: [ADR-0002](docs/decisions/0002-technology-baseline.md).

## Quick start (infrastructure only - there are no services yet)
```bash
cp .env.example .env                  # set passwords; REDIS_PORT=6380 if 6379 is taken
bash scripts/infra-up.sh              # PostgreSQL (7 DBs), Redis, Kafka (16 topics)
bash scripts/infra-up.sh obs          # Prometheus, Tempo, Grafana (http://localhost:3000)
pip install jsonschema openapi-spec-validator pyyaml && python scripts/validate-contracts.py
bash scripts/infra-down.sh            # stop (add --volumes to delete data)
```
Requirements and troubleshooting: [docs/development/local-setup.md](docs/development/local-setup.md).

## Navigation

| I want to... | Go to |
|---|---|
| understand the system | [docs/architecture/](docs/architecture/01-system-overview.md) (01 -> 05) |
| implement a service | [docs/services/](docs/services/README.md) + [OpenAPI](docs/contracts/openapi/) + [event catalog](docs/contracts/event-catalog.md) |
| know the safety rules | [docs/architecture/05-consistency-and-transactions.md](docs/architecture/05-consistency-and-transactions.md) |
| see my tasks | [Person 1](docs/development/person1-plan.md) / [Person 2](docs/development/person2-plan.md) |
| change a contract | [contract-change-policy](docs/contracts/contract-change-policy.md) |
| work in parallel | [parallel-workflow](docs/development/parallel-workflow.md), [CONTRIBUTING.md](CONTRIBUTING.md) |
| run experiments | [docs/experiments/](docs/experiments/results-template.md) |
| see decisions and open questions | [docs/decisions/](docs/decisions/README.md), [open-decisions](docs/decisions/open-decisions.md) |
| see schedule and risks | [roadmap](docs/development/roadmap.md), [risk register](docs/development/risk-register.md) |
| guide an AI coding agent | [CLAUDE.md](CLAUDE.md) |

## Repository layout
```
docs/            architecture, contracts (OpenAPI, event schemas), services, decisions, development, experiments, progress
services/        7 business microservices (one directory each; independent Maven projects)
libs/            gridpulse-platform: infrastructure-only shared code (no domain model)
infrastructure/  api-gateway, discovery-server, docker (compose), observability, kafka, database
simulator/       Python domain simulator
frontend/        React dashboard
tests/           contract, integration, performance, chaos, consistency
scripts/         local helper scripts and contract validation
```
Differences from the suggested layout, with reasons: added `libs/` ([ADR-0012](docs/decisions/0012-platform-starter-not-domain-library.md)), added `docs/contracts/simulator` and `docs/decisions/open-decisions.md`.

## Team
Person 1 - Grid intelligence and resource allocation. Person 2 - Simulation, events and resilience. Shared: gateway, discovery, Compose, tracing, Prometheus/Grafana, React dashboard, integration testing, documentation, deployment (split in [02-service-boundaries.md](docs/architecture/02-service-boundaries.md#4-ownership-and-review)).
