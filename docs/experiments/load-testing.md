# Experiment 1 - Load Testing

All numeric targets in this page are **hypotheses to be tested, not claims**. Shared definitions (SLOs, environment record, result layout, data export): [results-template](results-template.md). Owner: Person 1 (task P1-16), reviewer Person 2.

## 1. Objective
Characterise throughput, latency and correctness of the charging-request path under increasing steady load, find the load level at which the SLOs still hold, and show the safety invariants are unaffected.

## 2. Hypothesis
H1: with 2 feeders (capacity sized so some requests are rejected for capacity) the system sustains up to **~20 charging requests/s** (accepted `POST /sessions`) with `POST /sessions` p95 < 300 ms and < 1 % HTTP errors on the reference laptop; H2: end-to-end "request -> CHARGING" p95 < 5 s at that level; H3: INV-1..3 checkers report zero violations at every level. (20 req/s is an initial guess to be replaced by the measured knee.)

## 3. Environment
Full stack from compose (`infra`, `obs`) plus all services on the reference laptop; no other heavy apps; JVM options recorded; commit SHA recorded; machine spec recorded in `meta.json`. Reference seed data: topology from `simulator/scenarios/load-topology.json` (to be created in P1-16 from scenario schema): 2 feeders (e.g. 400 kW, 300 kW), 10 stations x 4 chargers, 500 vehicles registered. Gateway rate-limiting off.

## 4. Preconditions
Clean state (`infra-down --volumes`, `infra-up`), services started and READY, seed data created via simulator `setup` phase, Grafana annotations working, warm-up of 60 s at 2 req/s, baseline smoke (1 request completes end to end).

## 5. Workload
k6 `ramping-arrival-rate` (open model) against the gateway: `POST /api/v1/sessions` with unique `Idempotency-Key`, random vehicle from the pool (vehicles with an open session are skipped by client bookkeeping), random SoC/departure. Stages: 2, 5, 10, 20, 30 req/s, 3 minutes each, with 30 s ramps. A background poller samples `GET /sessions/{id}` for 5 % of sessions to measure time-to-CHARGING. Completed sessions are cancelled by the script after 30 s to recycle vehicles/capacity (documented simplification: this is **HTTP load**, not domain simulation).

## 6. Procedure
1. Record environment (script writes `meta.json`). 2. Start annotation `exp1-start`. 3. Run k6 with output to JSON. 4. Annotate each stage. 5. After the last stage wait for queue drain (`gridpulse_allocation_queue_size == 0` or 5 min). 6. Run invariant checkers (P1-14). 7. Export metrics. 8. Annotation `exp1-end`. 9. Repeat the whole run **3 times**.

## 7. Metrics
k6: `http_req_duration` p50/p95/p99 per endpoint, `http_req_failed`, iterations/s. Prometheus: per-service request rate and latency, `gridpulse_allocations_total{outcome}`, `gridpulse_session_time_to_charging_seconds`, `gridpulse_reservation_lock_wait_seconds`, Hikari pending, Kafka lag per group, outbox pending, CPU/heap per JVM, DLQ count. Correctness: checker results, `gridpulse_capacity_violations_total`.

## 8. Success criteria
SLO table in [results-template §2](results-template.md#2-service-level-objectives-used-by-the-experiments) satisfied at the target stage in 3/3 runs; zero invariant violations at all stages; no DLQ messages; no service restarts.

## 9. Expected failure modes
Grid feeder lock contention (rising `lock_wait`); Allocation queue growth when capacity is exhausted (expected, not an error); Kafka consumer lag on `session.events`; Hikari pool exhaustion in Session; gateway timeouts at highest stage; client-side vehicle pool exhaustion (test-harness artefact, must be distinguished from system failure).

## 10. Data collection
`scripts/export-metrics.py` (to be written in P1-16) queries Prometheus `query_range` for the metric list over the run window and stores JSON; Grafana PNG exports (Platform Health + Allocation dashboards); k6 `--summary-export` and `--out json`; `docker stats --no-stream` sample every 10 s.

## 11. Result storage
`docs/experiments/results/exp1-load/<UTC timestamp>-run<N>/{meta.json,k6-summary.json,metrics/*.json,grafana/*.png,checkers.json,report.md}`. Large raw files stay in git-ignored `tests/performance/results/raw/`.

## 12. Cleanup
Cancel all open sessions (script), run reconciliation (`POST /reconciliation/runs`), verify `GET /feeders/{id}/audit` consistent, optionally `infra-down --volumes`. Remove raw files not referenced by the report.
