# Grafana dashboards

The Person 2 dashboards `gp-kafka-events.json` and `gp-resilience-chaos.json` are provisioned from this folder using the `prometheus` datasource UID. They cover outbox, event processing, telemetry, stations, incidents, reconciliation and simulator metrics. Consumer lag and ignored-event panels show data only if those series are exposed; their availability is not yet verified. The simulator endpoint is available only during a run started with `--metrics-port 9108`. A missing series is not evidence of zero. Person 1 owns the platform and allocation/grid dashboards. See [observability architecture](../../../../docs/architecture/07-observability.md).


## Final dashboard set (generated)

`python scripts/dev/gen_dashboards.py` writes the four required dashboards; every expression uses a metric a service really exports and is checked by `python scripts/validate-dashboards.py [--grafana-auth user:pass]` against a live Prometheus (evidence: `docs/progress/evidence/dashboards-validation-*.json`).

| uid | Title | Content |
|---|---|---|
| `gp-system-overview` | 1 - System Overview | availability, throughput, p50/p95/p99, 5xx rate, CPU, heap, restarts |
| `gp-kafka-processing` | 2 - Kafka and Event Processing | published/consumed rate, lag, latency, duplicates, retries, dead letters, outbox backlog |
| `gp-ev-grid` | 3 - EV Charging and Grid Allocation | sessions, requests, capacity/allocated/available kW, acceptance/rejection, violations, completions |
| `gp-resilience-recovery` | 4 - Resilience and Recovery | incidents, failures, recovery duration, circuit breakers, retries, escalations, reconciliation |

Person 2's original `gp-kafka-events` and `gp-resilience-chaos` are kept unchanged (some of their panels reference metrics that exist only while the simulator runs or after a first resolved incident). Panels that stay empty until an event happens (recovery-duration timer) say so in their description.

Distributed tracing: `python tests/integration/real_trace.py` (needs `--gateway` stack + `scripts/infra-up.sh obs`). Services export OTLP to Tempo (`:4318`); Person 1's outbox stores `traceparent` + `x-correlation-id` with each event and the relay puts them (plus `x-event-id`, `x-event-type`) on the Kafka record, so a trace crosses the Kafka hops.
