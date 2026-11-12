# 01 - System Overview

## 1. What GridPulse is

GridPulse simulates an EV charging network in which many charging stations share limited feeder/transformer capacity. It decides, continuously and under failure, **how much power each charging session may draw** while never allowing committed power to exceed a feeder's limit. It is a **distributed-systems experimentation platform, not a real grid controller**: the "hardware" is a Python simulator.

The project's academic goal is to demonstrate - with measured, reproducible evidence - microservices, event-driven communication, polyglot persistence, resilience, observability and chaos/recovery behaviour. Correctness of capacity accounting is the central technical problem; everything else supports demonstrating and stressing it.

## 2. Context and building blocks

```mermaid
flowchart LR
  subgraph Clients
    UI[React Dashboard\n:5173]
    SIM[Python Simulator\nsimulated EVs + chargers]
    K6[k6 load tests]
  end
  subgraph Edge
    GW[API Gateway\nSpring Cloud Gateway :8080]
    EU[Eureka Discovery :8761]
  end
  subgraph Services["Business microservices (Spring Boot 4 / Java 21)"]
    VEH[Vehicle :8081]
    STA[Station :8082]
    GRID[Grid Capacity :8083]
    ALLOC[Allocation :8084]
    SESS[Charging Session :8085]
    MET[Metering :8086]
    INC[Incident & Recovery :8087]
  end
  subgraph Data
    PG[(PostgreSQL 17\n7 databases)]
    RD[(Redis\nephemeral)]
    KF{{Apache Kafka\nKRaft}}
  end
  subgraph Obs["Observability"]
    PROM[Prometheus]
    TEMPO[Tempo]
    GRAF[Grafana]
  end
  UI --> GW
  K6 --> GW
  SIM -->|REST via gateway| GW
  SIM ==>|raw telemetry| KF
  GW --> VEH & STA & GRID & ALLOC & SESS & MET & INC
  Services -. register / lookup .-> EU
  Services --> PG
  STA --> RD
  MET --> RD
  Services <--> KF
  Services -. /actuator/prometheus .-> PROM
  Services -. OTLP traces .-> TEMPO
  PROM --> GRAF
  TEMPO --> GRAF
```

## 3. Core idea in one paragraph

A client asks for charging (`POST /sessions`). The **Charging Session Service** durably records it and emits `charging.requested`. The **Allocation Service** picks a charger, claims it at the **Station Service**, computes a power proposal and asks the **Grid Capacity Service** to reserve it. Only the Grid Capacity Service can commit capacity; it does so in one PostgreSQL transaction that is serialized per feeder. On success the Session Service confirms the reservation and the session starts charging. The simulator streams meter readings through Kafka to the **Metering Service**, whose progress events let the Session Service detect completion. If capacity shrinks, a station dies or a service crashes, the **Incident & Recovery Service** and the services' own recovery logic converge the system back to a consistent state - and capacity is never over-committed in the meantime.

## 4. The seven business services

| # | Service | Owner | Port | DB | One-line purpose |
|---|---|---|---|---|---|
| 1 | Vehicle | Person 2 | 8081 | `vehicle_db` | Vehicle reference data |
| 2 | Station | Person 2 | 8082 | `station_db` + Redis | Stations, chargers, availability, exclusive charger claims |
| 3 | Grid Capacity | Person 1 | 8083 | `grid_db` | **Sole authority** for feeder capacity and reservations |
| 4 | Allocation | Person 1 | 8084 | `allocation_db` | Power allocation algorithm and reserve/claim orchestration |
| 5 | Charging Session | Person 1 | 8085 | `session_db` | Authoritative session lifecycle (state machine) |
| 6 | Metering | Person 2 | 8086 | `metering_db` + Redis | Telemetry ingestion, energy accounting |
| 7 | Incident & Recovery | Person 2 | 8087 | `incident_db` | Incidents, reconciliation, DLQ replay |

Infrastructure applications (not business services): **API Gateway** (:8080, lead Person 1) and **Discovery Server / Eureka** (:8761, lead Person 1). Details: [02-service-boundaries.md](02-service-boundaries.md).

## 5. Why microservices here (and where a modular monolith would win)

**Honest position.** For a real product of this size, a single modular monolith would be simpler, faster and cheaper to operate. GridPulse uses microservices because (a) the course requires demonstrating them and (b) the system has genuine *differences in scaling and failure profile* that make the split instructive:

| Boundary | Independent-deployment justification | Where a monolith would be simpler |
|---|---|---|
| Grid Capacity | Correctness-critical, low-volume, must stay up and be *conservative*; scaled and deployed far less often than the rest. | Reservation + allocation in one transaction would remove the reserve/claim/confirm protocol entirely. |
| Allocation | CPU-bound algorithm; can be scaled/replaced (algorithm versions) without touching capacity accounting. | Same JVM call instead of REST + events. |
| Charging Session | Lifecycle state machine with its own audit trail. | Could be a module of Allocation. |
| Metering | Very high write volume (telemetry); needs independent scaling and must be allowed to *fall behind* without affecting charging. | A table in the session DB, written synchronously. |
| Station / Vehicle | Reference data with different change rates; Station owns liveness. | Vehicle in particular is thin; kept separate for ownership clarity (it gives Person 2 a quick, low-risk first service and a Kafka producer to learn on). |
| Incident & Recovery | Must survive when other services are down, so it cannot live inside them. | A scheduled job in a monolith. |

**Operational trade-offs accepted** (and measured in the experiments): network hops add latency and failure modes; there are no cross-service ACID transactions (we use reservations, idempotency and reconciliation instead); debugging needs distributed tracing; local development needs ~10 processes (mitigated by profiles and contract stubs); eventual consistency must be explained to users of the dashboard. See [ADR-0001](../decisions/0001-monorepo-contract-first.md) and [ADR-0005](../decisions/0005-hybrid-sync-async-communication.md).

## 6. Scope

**In scope (MVP):** everything in [roadmap](../development/roadmap.md) "MVP". **Out of scope:** real hardware/OCPP, payments, user accounts/authentication ([ADR-0011](../decisions/0011-no-authentication-in-mvp.md)), ML forecasting, Kubernetes, multi-region.

## 7. Technology baseline

Java 21, Spring Boot 4.0.9, Spring Cloud 2025.1.4, Maven, PostgreSQL 17, Redis, Apache Kafka 4.2 (KRaft), OpenTelemetry + Prometheus + Grafana + Tempo, React + TypeScript + Vite, Python 3.11+, Docker Compose. Verification status and exact artifacts: [ADR-0002](../decisions/0002-technology-baseline.md).

## 8. Reading order for a new contributor

1. This page -> [02-service-boundaries.md](02-service-boundaries.md) -> [03-communication-patterns.md](03-communication-patterns.md) -> [05-consistency-and-transactions.md](05-consistency-and-transactions.md).
2. Your service doc in [../services/](../services/README.md).
3. [../development/parallel-workflow.md](../development/parallel-workflow.md) and your plan ([Person 1](../development/person1-plan.md) / [Person 2](../development/person2-plan.md)).
