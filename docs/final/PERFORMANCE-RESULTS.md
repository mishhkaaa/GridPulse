# Performance results

> **Measured BEFORE gateway authentication existed (ADR-0020) and on Docker Compose, not Kubernetes.** These are not the numbers of the authenticated stack and must not be reported as such; they have not been repeated since.

Executed 2026-11-22 19:36-20:47 UTC on the **isolated containerised stack** (`gridpulse-iso`, freshly reset, deterministic fixture `high` seed 21: 3000 vehicles, 25 stations x 4 chargers = 100 chargers, feeder 20 000 kW). Command: `GRIDPULSE_PROJECT=gridpulse-iso bash tests/performance/run_benchmarks.sh 3` (log `.run/logs/bench_suite.log`, not committed). Raw data: `tests/performance/results/{load,spike,stress}-20261122T*` (`summary.json`, `steps.csv`, `samples.csv`, charts `latency_throughput.png`, `resources.png`).

**Environment caveat.** Seven services, gateway, PostgreSQL, Kafka, Redis, Prometheus, Tempo, Grafana and the Python open-loop load driver share one 12-thread laptop (JVMs `-Xmx384m`). The numbers describe this machine, not the architecture. k6 was not used (not installed).

Workload: `POST /api/v1/sessions` through the gateway (the system answers 202 and processes allocation asynchronously). Each run starts with a 15 s warm-up on disjoint vehicles (not measured). Between runs: cancel all open fixture sessions, 45 s settle.

## 1. Load (5/10/20/30/40 req/s, 25 s per step, 3 repetitions)
| Offered rps | p95 ms rep1 / rep2 / rep3 | **median p95** | error rate rep1 / rep2 / rep3 | achieved rps rep1 / rep2 / rep3 |
|---|---|---|---|---|
| 5 | 2663 / 184 / 368 | 368 | 0 / 0 / 0 | 5.0 / 5.0 / 5.0 |
| 10 | 301 / 380 / 121 | 301 | 0 / 0 / 0 | 10.0 / 10.0 / 10.0 |
| 20 | 535 / 2676 / 167 | 535 | 0 / 0 / 0 | 19.9 / 18.9 / 19.8 |
| 30 | 3934 / 25030 / 22622 | 22622 | 0.1 % / 60.7 % / 0 | 25.9 / 7.5 / 20.8 |
| 40 | 10549 / 21878 / 31115 | 21878 | 64.8 % / 67.1 % / 0 | 12.4 / 8.0 / 21.5 |

Errors at 30-40 rps are gateway 502s (and 8 x 500) in repetitions 1-2; repetition 3 returned 202 for everything but with 10-40 s latency.

**Reading.** Up to 10 rps every repetition is clean. 20 rps is clean on error rate in all three runs but p95 exceeded 1 s in one of three. From 30 rps the front door degrades sharply and **results are not repeatable** (the same step produced 0.1 %, 61 % and 0 % errors). I report the range, not a single number.

## 2. Spike (5 -> 25 rps for 20 s -> 5 rps, 3 repetitions)
| Rep | base p95 ms | spike: accepted / issued, p95 ms | recovery p95 ms, errors | lag back to ~0 |
|---|---|---|---|---|
| 1 | 649 | 187 / 500 (502s), 12 722 | 288, 0.3 % | 75.9 s |
| 2 | 215 | 500 / 500, 8 514 | 114, 0 | 4.7 s |
| 3 | 168 | 500 / 500, 369 | 340, 16.7 % (50 x HTTP 409) | 4.9 s |

Recovery to base latency after the spike was observed in every repetition (p95 114-340 ms). Spike behaviour varies from "62 % rejected" to "no impact on intake" between identical runs.

## 3. Stress (10 rps steps of 10 s, stop at SLO violation p95 > 1000 ms or errors > 1 %, 1 run)
Max sustainable offered rate **20 rps**; first violation at 30 rps (p95 1575 ms, 0 errors); at 40 rps p95 14.3 s, 2.5 % errors (409/502), achieved 19.6 rps. One run only, so this is a single observation, consistent with load repetition 1-3.

## 4. Throughput by pipeline stage (per run, whole window)
| Run | 1 issued/s | 2 acked 202/s | 3 allocation decisions/s | 4 admitted to CHARGING/s (count) | 5 completed |
|---|---|---|---|---|---|
| load 1 | 19.8 | 14.9 | 14.9 (1906 retryable-reject, 70 created) | 0.53 (70) | 0 |
| load 2 | 16.7 | 9.5 | 9.5 (1429, 70) | 0.45 (70) | 0 |
| load 3 | 16.7 | 16.7 | 16.8 (2555, 86) | 0.45 (71) | 0 |
| spike 1 | 8.3 | 5.6 | 5.6 (566, 70) | 0.61 (70) | 0 |
| spike 2 | 8.4 | 8.4 | 8.4 (880, 70) | 0.62 (70) | 0 |
| spike 3 | 8.6 | 8.2 | 8.2 (900, 0) | **0 (0)** | 0 |
| stress | 19.8 | 19.6 | 19.6 (935, 55) | 1.09 (55) | 0 |

Observations (measured):
- Intake (stages 1-2) tracks the offered rate until the knee; **admission to CHARGING is ~0.5-1 sessions/s and about 70 sessions per run** regardless of offered load; everything else ends `WAITING` (retryable rejection, retried every 10 s by Allocation's retry queue). Peak Kafka lag was on Allocation (33-121 messages); other services ~0.
- Stage 5 (completions) is **0 in every run by construction**: a charge takes longer than the run window. Completion throughput was NOT measured; `docs/experiments/` soak is where it would be.
- Peak CPU of any service was 25 % of its allotment of cores (Vehicle in spike 1; Charging Session 12-23 %): no service was CPU-saturated, so the bottleneck is not raw CPU.
- Likely first bottleneck: the admission path (Allocation decision -> Station claim / Grid reservation, serialised retries), together with the gateway/Session intake above 20 rps. **This is an inference from the stage rates and lag; I did not isolate it with a profiler.**

## 5. Anomalies (not explained)
- **Spike repetition 3 admitted zero sessions** (900 accepted, all `WAITING`) while repetitions 1-2 admitted 70. The cause is **UNRESOLVED**. The incident database shows a `STATION_OUTAGE` wave for all 25 stations at the start of every run (the fixture stations have no heartbeat between runs; the driver revives them), which is a candidate, as is residual claim state after the cleanup of repetition 3's predecessor (2655 sessions cancelled, 45 s settle). I did not verify either. Consequence: repetitions are **not fully independent** (a harness limitation) and the spike result for admissions is 70/70/0.
- Wide run-to-run variance at >= 20 rps (see tables) is itself a finding: the system on this machine has no stable operating point above ~20 rps.

## 6. Allocation before/after comparison
**Not re-run as a controlled comparison.** Earlier runs exist (`tests/performance/results/load-20261119T*`, `load-20261120T*`, `stress-20261119T*`) from the development stack before the Allocation changes, with a different fixture and without warm-up; they are **historical** and not comparable with the table above. No claim of improvement is made.

## 7. Verdict
| Item | Status |
|---|---|
| Load, 3 repetitions, warm-up, median/range | PASS (executed; results variable above 20 rps) |
| Spike 5x, 3 repetitions | PASS executed; one anomalous repetition (UNRESOLVED) |
| Stress, step-up to violation | PASS executed, 1 run |
| Per-stage throughput | PASS for stages 1-4; stage 5 (completions) NOT MEASURED |
| Charts | produced per run (PNG in each result directory) |
| Controlled before/after Allocation comparison | NOT RUN |
| Post-run invariant check on this data | NOT RUN (the following chaos/soak checks cover INV-1..9; see their documents) |
