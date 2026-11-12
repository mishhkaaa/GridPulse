# 07 - Observability

Two audiences, two tools. **Grafana** = system health, performance and reliability (for developers and the experiments). **React dashboard** = business operations (for an "operator"). Neither shows fabricated numbers: every panel is backed by a real metric or API, and experiment results come only from recorded runs ([results-template](../experiments/results-template.md)).

## 1. Pipeline

```mermaid
flowchart LR
  subgraph Each Spring Boot service
    MM[Micrometer metrics] --> ACT[/actuator/prometheus/]
    OT[OpenTelemetry tracing\nbridge + OTLP exporter]
    LOG[JSON logs\ntraceId, spanId, correlationId]
  end
  ACT -- scrape 5s --> PROM[Prometheus]
  OT -- OTLP/HTTP :4318 --> TEMPO[Tempo]
  PROM --> GRAF[Grafana]
  TEMPO --> GRAF
  LOG --> STDOUT[stdout / files in experiments]
  GRAF -. exemplars / trace links .-> TEMPO
```

No OTel Collector in the MVP (services export directly to Tempo) to save RAM; adding one later is a config-only change ([ADR-0015](../decisions/0015-static-prometheus-direct-otlp.md)). Log aggregation (Loki) is out of scope; logs are structured so `grep correlationId` / trace id works.

## 2. Tracing
- Library: Spring Boot 4 OpenTelemetry support (`spring-boot-starter-opentelemetry`, verified to exist in 4.0.9) with OTLP/HTTP export to `http://localhost:4318`. Sampling 100 % in dev/experiments (`management.tracing.sampling.probability=1.0`), reduced for soak if overhead matters (measured, not assumed).
- REST: W3C `traceparent` propagated automatically by instrumented clients/gateway.
- Kafka: producers inject `traceparent` into record headers, consumers extract it and continue the trace (Spring Kafka observation enabled: `spring.kafka.template.observation-enabled` / `listener.observation-enabled`). The outbox row stores the originating `traceparent` in `headers` so the relayed event continues the **original request's trace**, not the relay's. This is the trickiest piece; owner Person 2 (SH-05); verified by an integration test that asserts one trace spans Session -> Allocation -> Grid -> Session.
- Naming: span names are low-cardinality (`POST /api/v1/reservations`, `kafka consume allocation.created`).

## 3. Correlation IDs
`X-Correlation-Id` is created at the gateway if absent, stored in MDC (`correlationId`), copied to outgoing HTTP headers, event envelope field `correlationId` and Kafka header `x-correlation-id`, and echoed in every error body. It identifies a business flow across traces; `causationId` links an event to its direct cause.

## 4. Logging
JSON, one line per event: `timestamp, level, service, message, traceId, spanId, correlationId, sessionId?, feederId?, eventId?`. Never log secrets or full payloads of high-volume telemetry. Level policy: INFO for state transitions and decisions, WARN for handled anomalies (stale event ignored, breaker open), ERROR for unexpected failures (and DLQ).

## 5. Metric catalogue

Prefix `gridpulse_` for custom metrics; all carry the common tag `service`. Framework metrics keep their standard names.

### 5.1 Technical metrics (Grafana: *Platform Health*, *Kafka & Events*, *Resilience*)

| Metric (source) | Panel |
|---|---|
| `http_server_requests_seconds_{count,sum,bucket}` (Micrometer; enable percentile histograms) -> rate, p50/p95/p99 by `service,uri,status` | Throughput, latency |
| Error rate = `5xx / total` from the same metric | HTTP error rate |
| `kafka_consumer_fetch_manager_records_lag_max` (and per-partition) | Consumer lag |
| `spring_kafka_listener_seconds` (observation) + `gridpulse_event_processing_seconds{eventType}` (event `occurredAt` -> handled) | Kafka processing latency / end-to-end event latency |
| `process_cpu_usage`, `system_cpu_usage` | CPU |
| `jvm_memory_used_bytes{area}`, `jvm_gc_pause_seconds`, `jvm_threads_live_threads` | Memory, GC |
| `hikaricp_connections_{active,idle,pending,max}` | DB pool usage |
| `resilience4j_retry_calls_total{kind}` | Retries |
| `resilience4j_circuitbreaker_state{name,state}`, `_calls_seconds` | Breaker state |
| `process_uptime_seconds` (drop = restart), `up` | Restarts |
| `gridpulse_outbox_pending`, `gridpulse_outbox_oldest_age_seconds` | Outbox health |
| `gridpulse_dlq_messages_total{topic}` | Dead letters |
| `gridpulse_events_ignored_total{reason}`, `gridpulse_events_duplicate_total` | Idempotency in action |

### 5.2 Domain metrics

| Metric | Type | Owner | Meaning |
|---|---|---|---|
| `gridpulse_sessions_active` (gauge by `status`) | gauge | Session | Active charging sessions |
| `gridpulse_charging_requests_total` | counter | Session | -> requests/s via `rate()` |
| `gridpulse_session_transitions_total{from,to}` | counter | Session | lifecycle flow, completion rate |
| `gridpulse_session_time_to_charging_seconds` | histogram | Session | request -> CHARGING latency |
| `gridpulse_feeder_capacity_kw{feeder}` / `gridpulse_feeder_reserved_kw{feeder}` / `gridpulse_feeder_available_kw{feeder}` | gauge | Grid | Allocated vs available |
| `gridpulse_capacity_violations_total{feeder}` | counter | Grid | **Books** violations (INV-1 audit failures). Must stay 0. |
| `gridpulse_reservation_operations_total{op,result}` | counter | Grid | create/confirm/release x ok/insufficient/expired/duplicate |
| `gridpulse_reservation_lock_wait_seconds` | histogram | Grid | feeder row-lock contention (key for Experiment 3) |
| `gridpulse_allocations_total{outcome,reason}` | counter | Allocation | rejection rate = rejected/total |
| `gridpulse_allocation_queue_size` | gauge | Allocation | waiting requests |
| `gridpulse_allocation_duration_seconds` | histogram | Allocation | algorithm + calls |
| `gridpulse_station_availability_ratio` | gauge | Station | available chargers / total |
| `gridpulse_chargers{status}` | gauge | Station | by derived status |
| `gridpulse_meter_readings_ingested_total`, `_duplicate_total`, `gridpulse_meter_gaps_total` | counter | Metering | telemetry health |
| `gridpulse_telemetry_ingest_lag_seconds` | gauge | Metering | now - `measuredAt` of newest handled reading |
| `gridpulse_metered_feeder_load_kw{feeder}` | gauge | Metering | measured load; Grafana derives physical overshoot = `max(0, metered load - gridpulse_feeder_capacity_kw)`, the "violation" the simulator can cause during curtailment lag |
| `gridpulse_incidents_open{type}`, `gridpulse_incidents_total{type}` | gauge/counter | Incident | incident count |
| `gridpulse_incident_recovery_seconds{type}` | histogram | Incident | time to recover |
| `gridpulse_reconciliation_findings_total{check,outcome}` | counter | Incident | R1-R5 |

## 6. Dashboards

| Dashboard (Grafana JSON in `infrastructure/observability/grafana/dashboards`) | Owner | Content |
|---|---|---|
| Platform Health (`gp-platform-health`) | Person 1 (SH-06) | up/restarts, throughput, p50/95/99, error rate, CPU/heap/GC, Hikari, breaker states |
| Allocation & Grid (`gp-allocation-grid`) | Person 1 (P1-15) | capacity vs reserved per feeder, allocation outcomes, queue, lock wait, violations |
| Kafka & Events (`gp-kafka-events`) | Person 2 (P2-14) | lag per group/topic, event latency, outbox pending, DLQ, duplicates |
| Resilience & Chaos (`gp-resilience-chaos`) | Person 2 (P2-18) | kill markers, recovery time, incident timeline, breaker flips |

React dashboard (business view, lead Person 1): feeder utilisation, live session table, waiting queue, station/charger status map, active incidents, last reconciliation result. It reads REST APIs via the gateway (polling every 2 s in the MVP; [open decision OD-08](../decisions/open-decisions.md)).

## 7. Experiment annotations
The k6 and chaos scripts write Grafana annotations (`POST /api/annotations`) at start/stop of each phase and at each kill/restart so graphs are self-documenting and screenshots are reproducible.
