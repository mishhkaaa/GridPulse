# Integration Plan and Shared Tasks

## 1. Shared tasks

| ID | Task | Lead | Second | Effort P1 / P2 (d) | Scope | Notes / acceptance |
|---|---|---|---|---|---|---|
| SH-01 | Review and sign off architecture, ADRs, open decisions; GitHub settings (branch protection, CODEOWNERS with real handles) | both | - | 0.5 / 0.5 | M | OD-00, OD-04 closed or recorded |
| SH-02 | Baseline verification: hello-world Boot 4.0.9 + Cloud 2025.1.4 with Eureka client, Kafka producer/consumer, OTel -> Tempo, Actuator/Prometheus, Flyway on the compose infra; JDK 21 + Maven wrapper decisions | P1 (Eureka/gateway side), P2 (Kafka/OTel side) | other | 1 / 1 | M | Outcome written into ADR-0002 "Consequences"; OD-01/02/03 closed. **Gate for every service task.** |
| SH-03 | Maven conventions: BOM import POMs, service skeleton recipe, `libs/gridpulse-platform` module build, per-service CI job template | P1 | P2 | 1 / 0.5 | M | A new service builds with `./mvnw verify` |
| SH-04 | Discovery server (Eureka) + API Gateway: routes per [api-catalog §1](../contracts/api-catalog.md), correlation-id filter, timeouts, per-route circuit breaker, error format | P1 | P2 | 2 / 0.5 | M | Route table equals api-catalog; actuator/prometheus |
| SH-05 | Distributed tracing: OTel wiring, REST propagation, Kafka header propagation, outbox `traceparent`, Tempo; one trace spans Session->Allocation->Grid->Session | P2 | P1 (REST + log correlation) | 1 / 2.5 | M | Integration test asserting trace continuity |
| SH-06 | Prometheus config finalization, Grafana provisioning, Platform Health dashboard | P1 | P2 | 1.5 / 0.5 | M | Panels from real metrics |
| SH-07 | Integration test harness: Python/pytest + httpx against the gateway, helpers for waiting on convergence, Kafka fixtures, invariant checkers hook | P1 | P2 | 2.5 / 0.5 | M | `pytest tests/integration` runs a scenario |
| SH-08 | React dashboard: feeders, sessions, queue, stations, incidents (P2: incident + telemetry views, simulator controls) | P1 | P2 | 3 / 1 | M | polling REST via gateway; business view only |
| SH-09 | Full-stack Compose `apps` profile: Dockerfile per service, health-based `depends_on`, memory limits | P2 | P1 | 1 / 1.5 | M | `docker compose --profile infra --profile apps up` starts everything on 16 GB |
| SH-10 | CI: per-service jobs, simulator job, frontend job, path filters | P1 | P2 | 1 / 0.5 | M | green on `main` |
| SH-11 | Integration checkpoints IC1-IC4 (3 d each person in total) | both | both | 3 / 3 | M | below |
| SH-12 | Final report assets, demo script, docs freeze, submission checklist | both | both | 1.5 / 1.5 | M | [roadmap §6](roadmap.md) |

(Totals of these columns feed [roadmap §2](roadmap.md).)

## 2. Checkpoints

| IC | When (week) | Scope | Exit criteria (all must be true) | Owner of the checkpoint |
|---|---|---|---|---|
| IC1 | end W4 | Infra up; Vehicle, Station, Grid, Session run standalone; messaging lib in use; events visible in Kafka; gateway + Eureka routing | each service passes its tests; `scripts/infra-up.sh` + services start; contracts unchanged or merged; trace of a REST call visible in Tempo | Person 1 |
| IC2 | end W7 | **End-to-end happy path**: register vehicle/station/feeder -> request session -> allocation -> reservation -> confirm -> CHARGING -> telemetry -> COMPLETED -> cleanup | scripted scenario passes unattended; INV checkers green; one trace spans the flow; Grafana shows the flow | Person 2 |
| IC3 | end W8 | Failure flows: no capacity -> WAITING -> allocated; capacity reduction curtailment; station outage -> pause/resume; reservation expiry; DLQ; reconciliation R1-R3 | scenario suite passes; simulator scenarios 1-6 run | Person 1 |
| IC4 | end W11 | All 6 experiments executed and recorded; fixes merged; docs match behaviour | results in `docs/experiments/results/`; checklist in roadmap §6 | both |

At each checkpoint: tag `ic<N>` on `main` (after both agree), update [integration-status](../progress/integration-status.md) with what passed, what failed, and the commit.

## 3. Integration test scenarios (harness, SH-07)
1. **Happy path** (IC2).
2. **Insufficient capacity -> waiting -> allocated** after another session completes.
3. **Concurrent burst**: N requests, invariants hold, accepted + rejected = N.
4. **Capacity reduction** during charging.
5. **Station outage** pause and resume.
6. **Duplicate and replayed events** (publish same fixture twice).
7. **Service restart mid-flow** (uses chaos tooling once available).

## 4. Rules for integration breakage
The person whose change broke `main`'s integration scenario fixes it first (revert is acceptable). A failing integration scenario is never "temporarily skipped".
