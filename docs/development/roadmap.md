# Roadmap

> **The timeline is provisional and adjustable.** It assumes 12 weeks (compressible to 10 by cutting the items in §4). Week 0 = contracts and infrastructure (this initialization).

## 1. Scope tiers

| Tier | Contents |
|---|---|
| **MVP** (must ship, tasks tagged M) | 7 services with the full charging flow, reserve/claim/confirm protocol, outbox + idempotent consumers + DLQ, curtailment, station outage handling, reconciliation, simulator with scenarios, gateway + Eureka, tracing, Prometheus/Grafana platform dashboard, basic React dashboard, all 6 experiments executed and reported |
| **Full target** (F) | DLQ replay API + offset tooling, specialised Grafana dashboards (allocation, Kafka, chaos), contract/DB-isolation test suite, richer dashboard views |
| **Stretch** (S, not planned) | upward re-adjustment of running sessions on capacity increase; API key at gateway; Debezium CDC; feeder sharding; Kafka multi-broker; TimescaleDB; Kubernetes manifests; OTel Collector/Loki |

## 2. Capacity and effort (planning estimates, not measurements)

Assumption: 12 weeks x ~4.5 focused days/week = **~54 days per person** (students with other commitments; adjust after week 2 using actual velocity recorded in the progress files).

| | Owned tasks | Shared tasks | Total | of which Full-tier (F) |
|---|---|---|---|---|
| Person 1 | 35.0 d | 19.0 d | **54.0 d** | 2.5 d |
| Person 2 | 39.0 d | 13.5 d | **52.5 d** | 3.5 d |

Sums are taken from [person1-plan](person1-plan.md), [person2-plan](person2-plan.md) and [integration-plan](integration-plan.md). **There is essentially no slack**: the plan exactly fills 12 weeks. Therefore the contingency policy is a *scope-cut order* (§4), not hidden padding. Re-estimate at the end of W2 and W5.

## 3. Weekly milestones

| Week | Person 1 | Person 2 | Milestone |
|---|---|---|---|
| W1 | SH-01, SH-02(P1 part), SH-03, P1-03, start P1-01 | SH-01, SH-02(P2 part), P2-01 Vehicle, start P2-03 | ADRs accepted; hello-world proves the version set |
| W2 | P1-01, P1-02 | P2-03 messaging lib, finish P2-01 | Grid CRUD; outbox lib API stable |
| W3 | finish P1-02, P1-05 concurrency tests, start SH-04 | finish P2-03, P2-02 Station | **TC-G-01 green** (core safety claim); Station with claims |
| W4 | P1-04, P1-06 Session create | P2-04 liveness, SH-05 start | **IC1** |
| W5 | P1-07 transitions, P1-09 Allocation scaffold, SH-04 done | P2-05 Metering ingest, P2-07 simulator core, SH-05 done | tracing across Kafka |
| W6 | P1-10 algorithm, P1-11 start, SH-07 harness | P2-06 progress, P2-07, P2-08 physics | harness runs first scenario |
| W7 | P1-11, P1-08 confirm/schedulers | P2-08, P2-10 Incident core, P2-09 | **IC2: end-to-end happy path** |
| W8 | P1-12 queue/abort, P1-14 checkers, SH-06, start SH-08 | P2-10, P2-11 reconciliation, SH-09 | **IC3: failure flows** |
| W9 | SH-08 dashboard, P1-16 k6 (Experiments 1-3) | P2-11/12, Metering tuning, SH-09 | Experiments 1-3 executed |
| W10 | P1-15, P1-18, fix findings | P2-17 soak (Exp 4), P2-15 chaos (Exp 5), P2-14/18 | Experiments 4-5 |
| W11 | P1-14 runs, fixes | P2-16 recovery (Exp 6), fixes | **IC4: all six experiments recorded** |
| W12 | SH-12 report/demo | SH-12 | submission |

## 4. Scope-cut order if behind (cut from the top)
1. Full-tier tasks: P1-15, P1-18, P2-12, P2-14, P2-18 (frees 6 d total).
2. React dashboard polish (SH-08) to feeders + sessions + incidents tables.
3. Simulator scenarios 6-8 reduced to flags on scenario 1.
4. Policy API (`PUT /policy`) and FCFS variant.
5. Soak duration 8 h -> 2 h; stress test to first SLO violation only.
6. Merge Vehicle into Station by ADR (saves ~1 d); merge Allocation into Session as a last resort (saves ~3 d, contracts preserved).
Never cut: INV-1 tests, outbox/idempotency, reconciliation R1/R3, Experiments 1-6 (shrink them, don't drop them).

## 5. Critical path
`SH-02 -> P2-03 (outbox lib) -> P1-04/P1-06 -> P1-07 -> P1-11 (needs P2-02 claims) -> P1-08 -> IC2 -> P1-14 checkers -> Experiments -> report`. Secondary: `P2-07 -> P2-08 -> IC2` (simulator) and `P2-05 -> P2-06 -> P1-08` (completion). The single biggest schedule risk is **SH-02** (the Boot 4 / Cloud 2025.1 combination is unverified at runtime) and **P2-03** (everyone waits on the outbox); both are front-loaded.

## 6. Acceptance criteria (project level)
1. INV-1..9 hold in all experiments (checker output attached).
2. Charging flow works end to end under the simulator, with traces and dashboards.
3. Each of the six experiments has a report built from [results-template](../experiments/results-template.md) with raw data location, environment and honest conclusions.
4. Every service meets its Definition of Done in [docs/services](../services/README.md).
5. Docs match implemented behaviour (no stale contracts; ADRs up to date).

## 7. Final submission checklist
- [ ] `main` green in CI; tag `v1.0`
- [ ] README quick start works on a clean clone (tested by the *other* person)
- [ ] All service READMEs and `docs/progress/*` current
- [ ] OpenAPI/event contracts validate; no undocumented endpoints/events
- [ ] 6 experiment reports + raw data references + Grafana screenshots
- [ ] Architecture diagrams render (Mermaid) and match contracts
- [ ] Open decisions resolved or listed with consequences
- [ ] Demo script rehearsed (simulator scenario + one chaos kill + recovery)
- [ ] No secrets in history (`git log -p | grep -i password` sanity check, `.env` not tracked)
- [ ] Known limitations section written (honest)
