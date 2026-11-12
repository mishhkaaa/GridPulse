# Simulator (Person 2)

Standalone Python application (not one of the seven business services). It plays the role of the outside world: **vehicles, drivers, charger hardware and grid faults**. **Status: not implemented** - design below; tasks P2-07 .. P2-10 in [person2-plan](../docs/development/person2-plan.md).

## What it does and does not do
- Does: register feeders (Grid API), stations/chargers (Station API) and vehicles (Vehicle API) through the **gateway**; request charging (`POST /sessions`); send station heartbeats; emulate charging physics and publish `meter.reading.recorded` to Kafka topic `gridpulse.telemetry.raw.v1` as "devices"; inject faults through the public fault APIs; cancel sessions on disconnect.
- Does **not**: touch any database, call internal-only paths, or decide allocations. It never "knows" the grant in advance: it learns the allocated power by polling `GET /sessions/{id}` (or the session's `allocatedPowerKw`) and charges at `min(granted, vehicle limit, taper)`.
- It is a **domain simulation load**, distinct from the **HTTP load tests** (k6, `tests/performance`), which hammer endpoints with arbitrary arrival rates and ignore domain physics. Use the simulator for realism and correctness scenarios; use k6 for throughput/latency/saturation.

## Time model
Two clocks. **Sim time** advances `speed` x faster than **wall time** (`speed=60` => 1 wall minute = 1 sim hour). Sim time drives *domain behaviour*: arrival process, dwell times, SoC growth (`dSoC = power x dt_sim / capacity`), reading timestamps' spacing. **All service-side timers (reservation TTL, heartbeat timeout, pause grace) are wall-clock** and unaware of speed ([assumption A-3](../docs/architecture/08-security-and-assumptions.md)). Consequences the simulator handles:
- Heartbeats and API calls are paced in wall time (`heartbeatIntervalWallSec`).
- `departureAt` sent to the API is `wallNow + (simDeparture - simNow)/speed` so deadlines are consistent with the services' wall clock.
- `measuredAt` in readings is wall time; `cumulativeEnergyKwh`/SoC are sim-physics values.
- Very high `speed` can make readings arrive faster than Metering ingests; that is the intended "high telemetry volume" lever.

## Determinism
One seed -> independent `numpy.random.Generator` per component (arrivals, fleet, faults, per-vehicle behaviour) via `SeedSequence(seed).spawn(n)`. The **action plan** (what to do at which sim time to which entity) is generated up front from the seed and is independent of service responses; its hash is `actionPlanSha256` in the run summary. Tests assert two runs with the same scenario+seed have the same hash, and that the plan generator is pure (no wall-clock, no network). Service *responses* (e.g. which charger was chosen) are not deterministic across runs and are not asserted.

## Inputs and outputs (exact schemas)
| Direction | File | Schema |
|---|---|---|
| In | `simulator/scenarios/*.json` | [scenario.schema.json](../docs/contracts/simulator/scenario.schema.json) (example: [scenario.example.json](../docs/contracts/simulator/scenario.example.json)) |
| Out | `<out>/actions.ndjson` | one JSON object per executed action: `{simTime, wallTime, kind, entityId, request?, status, latencyMs, error?}` |
| Out | `<out>/summary.json` | [run-summary.schema.json](../docs/contracts/simulator/run-summary.schema.json) |
| Out (Kafka) | `gridpulse.telemetry.raw.v1` | [meter.reading.recorded.v1](../docs/contracts/events/schemas/meter.reading.recorded.v1.schema.json) |

CLI (planned): `python -m gridpulse_sim run scenarios/normal.json --out runs/2026-.. [--speed 120] [--seed 7]`, `... plan scenarios/x.json` (print/hash the plan, no network), `... validate scenarios/x.json`.

## Scenarios (files to be created in `simulator/scenarios/` by P2-09)
| # | Scenario | Key parameters |
|---|---|---|
| 1 | normal demand | `arrivals.profile=constant` |
| 2 | morning/evening peaks | `profile=peaks`, centres 8.0 and 18.0 |
| 3 | sudden EV arrival spike | `profile=spike` |
| 4 | transformer capacity reduction | `faults.transformerDerate` |
| 5 | charging station outage | `faults.stationOutage` |
| 6 | charger disconnection | `chargerDisconnectProbability`, `chargerFaultProbability` |
| 7 | high telemetry volume | `telemetry.loadMultiplier`, high `speed` |
| 8 | recovery after service failure | scenario 1 plus an external chaos script restarting services (`tests/chaos`) |

## Planned layout
`simulator/gridpulse_sim/{cli.py, scenario.py (validation), plan.py (pure, seeded), clock.py, physics.py (charging curve), clients/{rest.py,kafka.py}, runner.py}`, `simulator/tests/` (pytest), `pyproject.toml`. Dependencies to be chosen at P2-07 and verified then (candidate: `httpx`, `confluent-kafka` or `kafka-python-ng`, `numpy`, `jsonschema`, `pytest`) - not pinned here on purpose.
