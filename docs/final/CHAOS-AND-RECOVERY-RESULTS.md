# Chaos and recovery results

Every result file is under `docs/progress/evidence/chaos/` (dev, host processes, 2026-11-19) or `docs/progress/evidence/chaos-iso/` (isolated containerised stack, 2026-11-21). Faults: SIGKILL of a host process, or `docker kill` / `docker start` of exactly `gridpulse-iso-<service>-1` (the tool refuses any project that is not `gridpulse-iso*`). After each Person 1 kill the invariants INV-1..9 plus "terminal sessions release their reservation and claim" are read from the authoritative PostgreSQL databases (`tests/consistency/recovery/checks.py::real_suite`).

## Summary
| Scenario | Last verdict | Runs | Where |
|---|---|---|---|
| grid-kill | PASS 16/16 | 1 valid (after 2 failing runs that exposed defects, fixed) | host processes |
| allocation-kill | PASS 16/16 | 1 | host processes |
| session-kill | PASS 16/16 | 1 | host processes |
| burst-restart | PASS 16/16 | 1 | host processes |
| incident-kill, kafka-pause, out-of-order, consumer-resume | PASS | 1 each | host processes |
| **station-kill** | **PASS 7/7** | 3 valid passes (2 + 1 extra) + 1 invalid run | isolated containers, **default** heartbeat timers |
| **metering-kill** | **PASS 15/15, 15/15, 13/13** | 3/3 | isolated containers |
| **duplicate-delivery** | **PASS 7/7** x 3 | 3/3 | isolated containers |

## The three scenarios that failed at the start of the sprint
| Scenario | Classification | Finding | Fix |
|---|---|---|---|
| station-kill | **APPLICATION DEFECT** (+ harness) | The detector's documented startup grace (ADR-0017: one heartbeat timeout after startup) started when the bean was *constructed*. On a slow boot the web server accepts heartbeats later, so the grace could be over before the first heartbeat could arrive and every station flapped OFFLINE. Also the check "telemetry kept flowing" used a fixed threshold of 20 readings, calibrated for the old 60x scenario. | Grace now starts at `ApplicationReadyEvent` (`LivenessService.markReady`); regression test `StationApiIT.theGraceWindowStartsWhenTheServiceIsReadyNotWhenTheBeanWasCreated` (Station 17/17; that it fails on the old code is reasoned, not demonstrated by running the old code). Thresholds now follow the scenario's real telemetry rate (`expected_readings`). |
| metering-kill | **HARNESS DEFECT** | (1) lag threshold of 20 vs ~10 readings actually produced in a 20 s outage at speed 4; (2) "sent 0": the harness waited 180 s for a simulator that drains for 240 s, killed it, and no summary was written; (3) the accounting equated *generated* readings with *stored* ones. | Wait longer than the drain and fail loudly if no summary exists; define the counters (`telemetryReadingsSent` = generated and handed to the producer, `telemetrySendErrors` = delivery failures, `readingCount` = persisted, duplicates dropped) and assert `sent - errors == stored + duplicates + invalid + unattached`. |
| duplicate-delivery | **HARNESS DEFECT** | Assertions were on *global* claim/incident sets, which move for unrelated legitimate reasons (other stations' heartbeat timeouts, reconciliation). | Everything is scoped to the entities referenced by the replayed events (their ids), including the "new incident events" check; precondition = those entities are quiescent. |

## Classification of other failures seen on the way
| Failure | Class |
|---|---|
| station-kill run 3 (20261121T135913Z): the "outage" lasted 18,967 s | **ENVIRONMENT LIMITATION**: the host went to sleep between the kill and the restart. Invalid run, kept as evidence. `scripts/keep-awake.ps1` now holds a process-level system-required flag (no power setting changed). |
| `ReadTimeout` in the first containerised attempts | **ENVIRONMENT LIMITATION**: `localhost` resolves to IPv6 first and Docker Desktop's IPv6 port forwarding stalls (30 s) while `127.0.0.1` answers in ~12 ms. All tooling and Kafka's advertised listener now use `127.0.0.1`. |
| allocation-kill (early) | **APPLICATION DEFECT** (found and fixed in the previous sprint): the `VEHICLE_UNKNOWN` grace counted outage time. |
| grid-kill (early) | **APPLICATION DEFECT** (fixed): a new allocation round never reached Allocation (the stored request kept the old round), so sessions stayed WAITING. |

## What is still not verified
The three scenarios were repaired against the containerised stack; the host-process stack was not re-run for them. kafka-pause and the broker-level scenarios were not repeated in containers. No chaos scenario was run with more than one fault at a time.
