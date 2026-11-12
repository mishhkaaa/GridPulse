# Documentation Index

| Folder | Contents |
|---|---|
| [architecture/](architecture/01-system-overview.md) | 01 overview, 02 boundaries, 03 communication, 04 data, 05 consistency (**read first**), 06 resilience, 07 observability, 08 security, 09 deployment |
| [contracts/](contracts/api-catalog.md) | API catalog + OpenAPI, event catalog + JSON Schemas, data models, error handling, change policy, simulator schemas |
| [services/](services/README.md) | one specification per microservice |
| [decisions/](decisions/README.md) | ADRs, [open decisions](decisions/open-decisions.md) |
| [development/](development/person1-plan.md) | plans, parallel workflow, integration plan, local setup, testing strategy, roadmap, risks |
| [experiments/](experiments/results-template.md) | six experiment designs + results template |
| [progress/](progress/project-status.md) | living status files |

Single sources of truth: REST = `contracts/openapi/*.yaml`; events = `contracts/events/schemas/*.json`; topics = `../infrastructure/kafka/topics.tsv`; invariants/state machine = `architecture/05-*`.
