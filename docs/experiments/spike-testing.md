# Experiment 2 - Spike Testing

Owner: Person 1 (P1-16), reviewer Person 2. Shared definitions: [results-template](results-template.md). Numbers are hypotheses.

## 1. Objective
Measure behaviour, degradation and **recovery time** when charging requests jump suddenly (e.g. a stadium event), and show the system sheds or queues load without violating capacity invariants.

## 2. Hypothesis
H1: a jump from 3 req/s to **10x (30 req/s)** for 60 s causes latency/queue growth but no failed accepted requests and no invariant violations; H2: after the spike, p95 of `POST /sessions` returns to within 20 % of baseline and `allocation_queue_size` and Kafka lag drain within **2 minutes** (target to be measured).

## 3. Environment
As [load-testing §3](load-testing.md) (same topology, same laptop state). Variants: (a) HTTP spike via k6; (b) domain spike via simulator scenario 3 (`profile=spike`, e.g. 300 EVs within 60 sim-seconds at speed 1).

## 4. Preconditions
Clean state; 5 minutes baseline at 3 req/s before the spike (steady state confirmed on Grafana: lag ~ 0, queue stable).

## 5. Workload
k6 `ramping-arrival-rate`: 3 req/s (5 min) -> instant step to 30 req/s (hold 60 s) -> 3 req/s (10 min recovery). Same request mix as Experiment 1. Run variant (b) separately with the simulator.

## 6. Procedure
Record env; annotate `spike-start`/`spike-end`; run k6; poll queue size/lag every second (script); run invariant checkers during (every 10 s) and after; export metrics; repeat 3 times each variant.

## 7. Metrics
Latency percentiles per 10 s window; error rate; accepted vs rejected vs queued counts; `allocation_queue_size`; consumer lag per group; outbox pending; time-to-charging distribution before/during/after; CPU/heap; breaker states; DB pool pending; **recovery time** = time from spike end until p95 and queue/lag are back within 20 % of baseline for 60 consecutive seconds.

## 8. Success criteria
Zero invariant violations; zero lost accepted requests (every 202 session is eventually in a state other than REQUESTED within 2 minutes after drain, or explicitly WAITING); recovery time measured and <= 2 min (hypothesis; report the actual value either way); no restarts, no DLQ growth.

## 9. Expected failure modes
Gateway/Session thread pool saturation; Hikari wait; Kafka lag on `charging.requested` (Allocation slower than intake); Grid feeder lock queueing; `GRID_UNAVAILABLE` rejections from timeouts (retryable); memory spike; client artefacts (k6 VUs exhausted - use pre-allocated VUs sized in the script).

## 10. Data collection
As Experiment 1 plus 1-second sampling of queue/lag during the spike.

## 11. Result storage
`docs/experiments/results/exp2-spike/<timestamp>-run<N>-<http|domain>/...` (layout as template).

## 12. Cleanup
As Experiment 1; additionally verify that no reservation remains HELD > TTL and that R1/R3 reconciliation finds nothing after drain (any finding is recorded as a result).
