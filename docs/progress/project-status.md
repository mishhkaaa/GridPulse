# Project Status

> **HISTORICAL SNAPSHOT - superseded.** The current state of the whole project is in [docs/final/PROJECT-COMPLETION-REPORT.md](../final/PROJECT-COMPLETION-REPORT.md) and [final-completion-status.md](final-completion-status.md). This file is kept as a record of how the project looked on the date it describes; statements below about missing services, stubs, unavailable Boot 4.0.9 or unwritten components are **no longer true**.


## 2026-11-14 update

The initialization snapshot below is historical. Person 2's four services, messaging, simulator and local recovery tooling now exist and run against Person 1 stubs. See [Person 2 status](person2-status.md) for commands and results. Real Person 1 service integration, gateway and enabled Eureka are not verified. Local chaos experiments have run, but no load or soak performance claims are available. The shared CI additions are drafted locally and have not run on GitHub.

_Last updated: 2026-11-13 by the initialization session (Claude Code on behalf of Person 2). Update this file at every integration checkpoint and after any meaningful change._

## Phase
**Week 0 - architecture, contracts and shared foundation complete (uncommitted).** No application code exists.

## What exists and its verification state

| Area | State | Evidence |
|---|---|---|
| Architecture docs 01-09, 7 service docs, ADR-0001..0015, open decisions | Written | `python scripts/validate-contracts.py` checks links only; content review by both developers pending (OD-00) |
| OpenAPI specs (7 + common) | Written, **valid OpenAPI 3.1** | validator run: 8 specs OK |
| Event schemas (23) + examples | Written, **examples validate against schemas** | validator run |
| Simulator scenario/summary schemas + example | Written, example validates | validator run |
| Mermaid diagrams (11) | Written; **all parse with the real Mermaid 11 parser** (syntax only, visual rendering not inspected) | node + `mermaid.parse`, run during initialization |
| Cross-document consistency (events<->topics<->service docs, task/ADR/OD ids, gateway prefixes) | Checked by a throw-away script; heuristic doc-mention matching | all consistent at time of writing |
| Docker Compose (`infra`, `obs`) | **Executed successfully** 2026-11-13 (Windows 11, Docker 29.2.0) | 3 infra containers healthy; 7 databases + roles; role isolation verified (`gp_session` denied on `grid_db`); 16 topics created; Prometheus ready, Tempo ready, Grafana healthy with Prometheus+Tempo datasources |
| Kafka topic creation script, DB init script | **Executed** as part of the compose run | as above |
| CI workflow | Written; **not run on GitHub** (nothing pushed) | the same commands were run locally except the GitHub runner itself |
| Spring services, gateway, eureka, simulator, frontend, libs | **Not started** | directories contain README only |
| Version baseline (Boot 4.0.9, Cloud 2025.1.4, ...) | Artifact existence and BOM alignment verified from Maven Central; **runtime compatibility unverified** | SH-02 closes this |
| Experiments | **None executed; no measurements exist** | - |

## Environment notes (machine of the initializing session)
Java 25.0.2 installed (target is 21), Maven not installed, Node 26.4.0, Python 3.13.7. Redis host port 6379 was occupied by another project, so a local `.env` used `REDIS_PORT=6380` (the `.env` is git-ignored).

## Next steps
1. Both developers review the docs; resolve OD-00 .. OD-05 ([open-decisions](../decisions/open-decisions.md)).
2. SH-02 baseline verification (gate), then Person 1 / Person 2 first tasks per their plans.
3. Create GitHub branch protection and CODEOWNERS.

## Milestone tracker

| Milestone | Planned | Status |
|---|---|---|
| Week 0 contracts + infra | W0 | done (needs review) |
| IC1 | end W4 | not started |
| IC2 | end W7 | not started |
| IC3 | end W8 | not started |
| IC4 | end W11 | not started |

See [person1-status](person1-status.md), [person2-status](person2-status.md), [integration-status](integration-status.md).
