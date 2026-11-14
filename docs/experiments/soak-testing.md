# Experiment 4 - Soak Testing

Owner: Person 2 (P2-17), reviewer Person 1. Shared definitions: [results-template](results-template.md). Numbers are hypotheses.

## 1. Objective
Run realistic domain load for a long time at moderate intensity to expose leaks and drift: memory growth, connection leaks, throughput decay, consumer lag creep, growing tables/partitions, reservation/claim leakage, error accumulation.

## 2. Hypothesis
H1: heap after full GC (per service) shows no monotonic growth > 10 % between hour 1 and the end; H2: throughput and p95 latency in the last hour are within 15 % of the first hour; H3: Kafka lag stays bounded (no upward trend); H4: error rate < 0.5 % and zero invariant violations; H5: `outbox_pending`, `processed_events` and partition counts stay within their retention-driven bounds.

## 3. Environment
Full stack, reference laptop plugged in, sleep disabled, **fixed JVM heaps** (e.g. `-Xmx384m` per service) recorded. Duration: **2 h smoke soak first, then the final run (target 8 h, decision OD-10)**. The simulator drives it (domain load), not k6.

## 4. Preconditions
Clean state; baseline 10 min; disk space >= 10 GB free; Prometheus retention >= test duration; logs rotated or limited; no deployments during the run.

## 5. Workload
Simulator scenario `soak.json`: mean arrivals with two demand peaks per simulated day and `speed` chosen so a "day" lasts ~1 h wall; low-rate charger disconnects and one configured station outage. Actual capacity utilization must be measured; it is not guaranteed by the scenario. Fixed seed recorded.

## 6. Procedure
Record env; start annotation; start simulator; every 15 minutes the soak runner (P2-17) samples: JVM heap-after-GC, RSS, threads, open FDs, Hikari active/pending, Kafka lag, outbox pending, table sizes (`pg_total_relation_size` via a read-only query role), session counts per status, throughput, p95, error counts; every hour run invariant checkers and a reconciliation run (record findings). At the end: stop arrivals, drain, final checks. Analysis script fits a linear trend to each series (slope + significance) and compares first-hour vs last-hour statistics.

Local runner: `python tests/performance/soak/runner.py --scenario simulator/scenarios/soak.json`. It writes metadata, simulator output, samples, checks and trend analysis under `tests/performance/results/raw/`; use `--duration-hours 8` for the eight-hour target and `--real-p1` only against the real owner services. Missing series and cross-service PENDING checks are recorded rather than treated as zero or passes. The default scenario targets the gateway and requires the full stack. The runner requests **dry-run** reconciliation and performs read-only database-size queries through the local PostgreSQL role; establish a dedicated read-only role before a shared-environment run. It does not collect GC logs or Grafana screenshots automatically, and reports heap-live metrics only where exposed; collect the remaining evidence separately. The simulator p95 gauge is cumulative, so it cannot by itself establish the first-hour versus last-hour latency comparison. OLS p-values assume independent residuals and should not be treated as conclusive for autocorrelated time series. A full two-hour or eight-hour experiment has not yet been run.

## 7. Metrics
Series listed above; derived: heap-after-GC slope (MB/h), throughput drift %, lag trend, reconciliation findings per hour (should not grow), restart counts.

## 8. Success criteria
H1-H5 hold, or deviations are explained with evidence; zero service restarts; invariants green every hour; sessions in non-terminal states at the end explainable (open at stop).

## 9. Expected failure modes
Slow heap growth (e.g. unbounded caches, Micrometer tag cardinality: watch `uri` and id-valued tags), Hikari leaks, partition-management bug at midnight rollover, Redis hash growth if TTL missing, stuck sessions (R5 findings), disk fill from Prometheus/Tempo/Kafka retention, Windows sleep/updates interrupting the run (record).

## 10. Data collection
Prometheus range queries every 15 min exported; `docker stats`; periodic Grafana panel PNGs; GC logs enabled (`-Xlog:gc*` to file) for post-hoc inspection.

## 11. Result storage
`docs/experiments/results/exp4-soak/<timestamp>/...` + `trend-analysis.json`.

## 12. Cleanup
Stop simulator, drain, reconcile, audit, archive raw logs outside git, `infra-down --volumes` to reclaim disk.
