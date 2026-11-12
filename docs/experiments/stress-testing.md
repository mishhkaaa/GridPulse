# Experiment 3 - Stress Testing

Owner: Person 1 (P1-16), reviewer Person 2. Shared definitions: [results-template](results-template.md). Numbers are hypotheses.

## 1. Objective
Increase load stepwise until a **defined SLO is violated or a resource saturates**, identify the first bottleneck, and observe how the system degrades (gracefully vs catastrophically) and recovers. This is deliberately bounded: it must not exhaust the developer's laptop.

## 2. Hypothesis
H1: the first bottleneck is the **per-feeder reservation lock in Grid Capacity** or Session/Allocation DB pools, not Kafka. H2: beyond the breaking point the system degrades by queueing and `503 DEPENDENCY_UNAVAILABLE`/retryable rejections, **never by over-allocating**. H3: after load returns to normal it recovers without manual intervention.

## 3. Definition of the breaking point (measurable, stops the run automatically)
The run stops at the **first** of: (a) SLO breach sustained 60 s: `POST /sessions` p95 > 1 s **or** HTTP 5xx > 5 % **or** time-to-charging p95 > 15 s; (b) saturation: any JVM heap > 90 % for 60 s, host free memory < 1.5 GB, or Kafka lag growing monotonically for 120 s; (c) a safety trip: any invariant violation (this is a defect, stop immediately); (d) hard cap: 120 req/s offered load. The last stage that satisfied all SLOs is the **maximum sustainable throughput**; the stage that violated is the **breaking point**.

## 4. Environment / Preconditions
As Experiment 1, plus an abort guard script (watches Prometheus + `docker stats` and signals k6 to stop). Laptop plugged in, power plan high performance, nothing else running.

## 5. Workload
k6 `ramping-arrival-rate`: start 5 req/s, +5 req/s every 2 minutes until a stop condition. Same request mix; vehicle pool sized for the cap (>= 5 000 vehicles). Domain variant (optional): simulator `telemetry.loadMultiplier` raised stepwise to stress the Metering ingest path separately (stop on the same conditions measured on telemetry lag > 60 s).

## 6. Procedure
Record env; annotate each stage; run with the guard; at stop: hold the load for 30 s (capture degraded behaviour), then drop to 3 req/s and measure recovery; run checkers; export; repeat 2 more times (3 runs, report the median breaking point and the spread).

## 7. Metrics
Everything in Experiment 1 plus: lock-wait histogram per stage, Hikari pending per service, thread pool queue sizes, GC pauses, Kafka lag growth rate, rejection reasons breakdown, circuit breaker open durations, resource ceilings (CPU %, heap, host memory).

## 8. Success criteria
The experiment **succeeds** if a breaking point is identified with evidence of the limiting resource, zero invariant violations occur (including under saturation), and the system recovers to baseline within 5 minutes after load removal. A low breaking point is a valid result.

## 9. Expected failure modes
Lock-wait explosion on one feeder; connection-pool timeouts; Session intake faster than Allocation (lag); heap pressure in Metering with `loadMultiplier`; Eureka heartbeat misses under CPU starvation (false deregistration); laptop thermal throttling (record CPU frequency if possible; repeated runs expose it).

## 10. Data collection / 11. Result storage / 12. Cleanup
As Experiment 1 (`.../exp3-stress/...`), plus the stop-condition log. Cleanup additionally: restart any service that was restarted by the OS, reconcile, audit all feeders, and note leftover HELD reservations/claims (count, age) as findings.
