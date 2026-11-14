# Experiment 5 - Chaos Testing

Owner: Person 2 (P2-15), reviewer Person 1. Shared definitions: [results-template](results-template.md). Numbers are hypotheses. Failure semantics being tested: [06](../architecture/06-resilience-and-recovery.md).

## 1. Objective
Terminate individual services during active charging and verify the system degrades as designed, never over-allocates, loses no accepted request, and returns to steady state without manual repair (other than restarting the process).

## 2. Hypothesis (per target; recovery targets to be measured)
| Target | H (behaviour during outage) | H (after restart) |
|---|---|---|
| Allocation | `charging.requested` lag grows; sessions stay REQUESTED/WAITING; existing CHARGING sessions unaffected; no reservation leak beyond TTL | backlog drains; queue clears; steady state < 60 s after restart |
| Station | claim calls fail -> retryable `STATION_UNAVAILABLE`; no new sessions start; heartbeats not processed; existing sessions continue | no spurious `station.offline` (startup grace); allocations resume < 60 s |
| Metering | telemetry lag grows; sessions do not complete; Incident raises `TELEMETRY_SILENT` | backlog drained, completions resume, no duplicate energy |
| Grid (stretch) | allocations rejected `GRID_UNAVAILABLE`; CONFIRMED sessions continue | audit consistent; allocations resume |
Global: INV-1..9 hold throughout; capacity-leak bound = reservation TTL (30 s) + claim TTL (60 s).

## 3. Environment
Full stack with services runnable as **separate processes/containers that can be killed individually** (task SH-09 provides the `apps` profile; before that, the chaos script kills local processes by port). Simulator scenario `normal` (steady state ~50 % utilisation).

## 4. Preconditions
Steady state for 5 minutes (lag ~0, queue stable, no incidents open); baseline metrics captured; checkers green.

## 5. Workload
Simulator scenario 1 (normal demand), seed recorded, moderate speed (e.g. 60). Faults are injected by `tests/chaos/chaos.py`, not by the simulator (scenario 8 = "recovery after service failure").

## 6. Procedure (per target, repeated 3 times, each from steady state)
1. Annotation `kill <svc>`. 2. Kill method: `docker kill` (SIGKILL, hard crash) for containers; also test graceful `docker stop` once per target for comparison. 3. Keep it down for 30 s (short) and in a separate run 120 s (long, > TTLs). 4. Restart; annotation `restart <svc>`. 5. Wait for convergence (all of: lag < 10, queue stable, no HELD reservation/claim older than TTL, `/health` READY). 6. Run checkers + reconciliation; record findings. 7. Record **recovery time** = restart -> convergence.

## 7. Metrics
Lag per group; outbox pending; sessions by status over time; allocation outcomes by reason; breaker states; incidents opened/resolved and `incident_recovery_seconds`; HELD reservation/claim counts and ages; duplicates ignored counters; DLQ count; time to READY; error rates at the gateway.

## 8. Success criteria
Behaviour matches §2 or deviations are documented as findings; zero invariant violations; zero accepted sessions lost (every 202 session id is queryable and moves out of REQUESTED eventually); no permanent leak (checkers + reconciliation clean after convergence); recovery within the hypothesised bounds or measured and explained.

## 9. Expected failure modes
Duplicate delivery after crash (must be absorbed); rebalance storms delaying recovery; Eureka stale instances causing 503s briefly; Hikari/Kafka reconnect delays; Station false offline after restart (bug if seen); Metering partition missing after restart; outbox relay double-publish.

## 10. Data collection / 11. Result storage
The local harness writes a result JSON containing a timeline, checks and metric snapshots under `tests/chaos/results/`; selected evidence is committed under `docs/progress/evidence/`. Optional `--grafana-annotations` writes local Grafana timeline annotations using `GRAFANA_ADMIN_PASSWORD` from the environment; annotation failures are recorded as PENDING in the result, without exposing credentials. The complete repeated experiment archive remains pending. List scenarios with `python tests/chaos/chaos.py list`, preview with `python tests/chaos/chaos.py run station-kill --dry-run`, and run an isolated fault with `python tests/chaos/chaos.py run station-kill --duration-sec 20 --confirm-destructive`. Kafka pause additionally requires `--allow-infra`. See [chaos README](../../tests/chaos/README.md) for safety and scenario details.

## 12. Cleanup
Restart everything, reconcile, audit, cancel leftover sessions, verify no incident remains OPEN (or document why).
