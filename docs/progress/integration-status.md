# Integration Status

> **HISTORICAL SNAPSHOT - superseded.** The current state of the whole project is in [docs/final/PROJECT-COMPLETION-REPORT.md](../final/PROJECT-COMPLETION-REPORT.md) and [final-completion-status.md](final-completion-status.md). This file is kept as a record of how the project looked on the date it describes; statements below about missing services, stubs, unavailable Boot 4.0.9 or unwritten components are **no longer true**.


## 2026-11-14 Person 2 update

The initial matrix below predates the implementation. Vehicle, Station, Metering and Incident build and have standalone tests; the simulator and stub-backed local flow exercise their APIs and event contracts. See [Person 2 status](person2-status.md) for exact evidence and current failures. Person 1's real Grid, Allocation and Session services, Eureka registration and gateway integration remain **PENDING**; stub-backed checks do not verify them. The historical telemetry-silence state and final integration checks remain open.

Maintained by both developers (upkeep: Person 1). Updated at every checkpoint and every contract PR.

## Contract versions

| Contract | Version | Last changed | Consumers notified |
|---|---|---|---|
| OpenAPI (7 services) | 1.0.0 | 2026-11-13 (initial) | - |
| Events (23 types) | schemaVersion 1 | 2026-11-13 (initial) | - |
| Topics (`infrastructure/kafka/topics.tsv`) | 16 topics | 2026-11-13 | - |
| Simulator scenario schema | 1 | 2026-11-13 | - |

## Service readiness matrix (for integration)

| Service | Builds | Standalone tests | Registered in Eureka | Behind gateway | Events validated | Used by simulator | Notes |
|---|---|---|---|---|---|---|---|
| Vehicle | - | - | - | - | - | - | not started |
| Station | - | - | - | - | - | - | not started |
| Grid Capacity | - | - | - | - | - | - | not started |
| Allocation | - | - | - | - | - | - | not started |
| Charging Session | - | - | - | - | - | - | not started |
| Metering | - | - | - | - | - | - | not started |
| Incident & Recovery | - | - | - | - | - | - | not started |
| Gateway / Eureka | - | - | - | - | - | - | not started |

## Checkpoints

| IC | Date | Result | Commit | Notes |
|---|---|---|---|---|
| IC1 | - | not reached | - | |
| IC2 | - | not reached | - | |
| IC3 | - | not reached | - | |
| IC4 | - | not reached | - | |

## Known integration issues
_None recorded._
