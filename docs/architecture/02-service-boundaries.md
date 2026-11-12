# 02 - Service Boundaries and Ownership

## 1. Authority matrix (who is the single source of truth for what)

| Fact | Authoritative service | Others hold |
|---|---|---|
| Vehicle attributes (battery, max kW, priority class) | Vehicle | Allocation: read model from `vehicle.*` events |
| Station, charger definition, station/charger health, charger claims | Station | Allocation: read model from `station.*`/`charger.*` events; claims queried via API |
| Feeder capacity limit, **committed power, reservations** | **Grid Capacity** | Allocation/Session store reservation *ids* and granted kW copies; never authoritative |
| Allocation decisions and the waiting queue | Allocation | Session: outcome only |
| Session lifecycle status and transitions | Charging Session | Metering/Station/Grid: `charging.*` events |
| Raw meter readings, delivered energy | Metering | Session: `deliveredEnergyKwh` copy from `meter.progress.updated` |
| Incidents, reconciliation runs, replay ledger | Incident & Recovery | none |

Rule: **a service may cache or copy another service's data, never decide it.** When copy and authority disagree, authority wins and reconciliation repairs the copy.

## 2. Service dependency graph

Solid = synchronous REST (strong requirement at that step). Dashed = Kafka events. Arrows point caller/producer -> callee/consumer.

```mermaid
flowchart TD
  SESS[Charging Session]
  ALLOC[Allocation]
  GRID[Grid Capacity]
  STA[Station]
  VEH[Vehicle]
  MET[Metering]
  INC[Incident & Recovery]

  ALLOC -- "POST /reservations" --> GRID
  ALLOC -- "POST /chargers/{id}/claims" --> STA
  SESS -- "POST /reservations/{id}/confirm" --> GRID
  INC -- "read + repair via owner APIs" --> GRID
  INC -- "read + repair via owner APIs" --> SESS
  INC -- "read + repair via owner APIs" --> STA

  SESS -. "charging.requested" .-> ALLOC
  ALLOC -. "allocation.created/rejected" .-> SESS
  VEH -. "vehicle.*" .-> ALLOC
  STA -. "station.* / charger.*" .-> ALLOC
  STA -. "station.offline / charger.faulted" .-> SESS
  GRID -. "grid.reservation.* " .-> SESS
  GRID -. "grid.* " .-> ALLOC
  SESS -. "charging.started/paused/resumed" .-> MET
  SESS -. "charging.completed/failed/cancelled" .-> GRID
  SESS -. "charging.started + terminal" .-> STA
  SESS -. "charging.terminal" .-> ALLOC
  MET -. "meter.progress.updated" .-> SESS
  MET -. "meter.progress.updated" .-> INC
  STA -. "station.*/charger.*" .-> INC
  GRID -. "grid.capacity.changed" .-> INC
  SESS -. "charging.started/paused/failed" .-> INC
  INC -. "incident.* (TELEMETRY_SILENT)" .-> STA
```

Synchronous edges are only three business calls (`reserve`, `claim`, `confirm`), all idempotent and bounded by timeouts and circuit breakers. Everything else is asynchronous by design ([03](03-communication-patterns.md)). No cycles exist among *synchronous* calls: Grid and Station call nobody.

## 3. Per-service boundary summary

Full per-service documents (endpoints, entities, failure modes, tests, Definition of Done) are in [../services/](../services/README.md). Here: what each service **is** and **is not**.

| Service | Is responsible for | Is NOT responsible for |
|---|---|---|
| Vehicle | CRUD of vehicles, `vehicle.*` events | SoC (a per-session input), session state, pricing |
| Station | Station/charger registry, heartbeat liveness, fault state, exclusive claims | Power limits of the grid, choosing which charger to use, session state |
| Grid Capacity | Feeder limits, reservation protocol, curtailment on reduction, reservation expiry, audit | Deciding *who* deserves power (priority is an input), charger state, sessions |
| Allocation | Scoring, power proposal, charger selection, waiting queue and retry, orchestrating reserve+claim | Committing capacity, session state, device telemetry |
| Charging Session | State machine, confirm step, completion detection, pause grace/timeouts | Computing allocations, storing readings |
| Metering | Telemetry ingestion, dedup, energy totals, progress events, measured feeder load | Billing, completion decisions (it only reports) |
| Incident & Recovery | Incident records, reconciliation (R1-R5), DLQ inspection/replay, recovery-time measurement | Fixing other services' data directly (owner API only) |

## 4. Ownership and review

| Area | Owner (writes code) | Mandatory reviewer |
|---|---|---|
| Vehicle, Station, Metering, Incident & Recovery, simulator, `libs/` messaging package, chaos/recovery tests | Person 2 | Person 1 |
| Grid Capacity, Allocation, Charging Session, `libs/` web package, consistency tests | Person 1 | Person 2 |
| Shared components | see table below | the other person |

| Shared component | Lead | Reviewer / second owner | Integration responsibility |
|---|---|---|---|
| API Gateway (`infrastructure/api-gateway`) | Person 1 | Person 2 | Person 1 (route table vs OpenAPI) |
| Discovery server (`infrastructure/discovery-server`) | Person 1 | Person 2 | Person 1 |
| Docker Compose / local env scripts | Person 2 | Person 1 | Person 2 |
| Distributed tracing (OTel wiring, Kafka header propagation, Tempo) | Person 2 | Person 1 (REST side, trace-id in logs) | Person 2 |
| Prometheus + Grafana infra + platform dashboard | Person 1 | Person 2 | Person 1 |
| React dashboard | Person 1 (lead, layout/state) | Person 2 (incident/telemetry views, simulator controls) | Person 1 |
| Integration test harness (`tests/integration`) | Person 1 (harness) | Person 2 (simulator-driven scenarios) | both, per scenario |
| CI workflows | Person 1 | Person 2 | Person 1 |
| Documentation upkeep | each updates own area | cross-review in PR | Person 1 owns `docs/progress/project-status.md` |
| Final deployment / demo script | Person 1 (compose-apps) | Person 2 (simulator scenarios) | both on the same day, tracked in [integration-plan](../development/integration-plan.md) |

Balance check (planning estimates summed from the two plans, see [roadmap §2](../development/roadmap.md)): Person 1 ~ 54 d (35 owned + 19 shared), Person 2 ~ 52.5 d (39 owned + 13.5 shared). Person 2 carries more services but each is simpler than Person 1's concurrency-critical trio; Person 1 carries more of the shared UI/gateway/CI work so final integration is not Person 2's alone.

## 5. Where boundaries are deliberately thin (watch for artificial splitting)

- **Vehicle** is thin. It stays separate to keep reference data out of the transactional trio, to give the simulator a clean registration target, and as a low-risk first Kafka producer. If time runs out it may be merged into Station *by ADR* (merging does not change any other contract because its events and API stay the same).
- **Allocation vs Charging Session** share a flow but not a lifecycle: Allocation can be re-run/replaced (algorithm versions) while a session lives for hours. Merging them would be the first simplification if the team falls behind; the contracts would be preserved.
