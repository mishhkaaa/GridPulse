# Observability verification

Environment: the **isolated containerised stack** (`gridpulse-iso`, [DEPLOYMENT-VERIFICATION](DEPLOYMENT-VERIFICATION.md)), executed 2026-11-22 on one Windows laptop. Status vocabulary: Implemented / Executed / Verified / Not verified / Blocked.

## 1. Dashboard queries
Command: `python scripts/validate-dashboards.py --grafana-auth <user:password>` (runs every PromQL expression of every provisioned dashboard against the live Prometheus and checks provisioning in Grafana).

| Run | Result | Evidence |
|---|---|---|
| Start of the sprint (historical, dev stack) | 62 DATA / 7 EMPTY / 0 ERROR | `dashboards-validation-20261119T100434Z.json` |
| Isolated stack, before controlled events | 68 DATA / 1 EMPTY | `dashboards-validation-20261122T190118Z.json` |
| **Isolated stack, with a simulation running and the controlled events done** | **69 DATA / 0 EMPTY / 0 ERROR; all 6 dashboards provisioned** | `dashboards-validation-20261122T190418Z.json` |

### Classification of the seven formerly empty queries
| Panel | Class | Cause and action |
|---|---|---|
| Incident recovery p95 (`gp-resilience-chaos`) and Recovery duration p95 (`gp-resilience-recovery`) | VALID BUT NO OBSERVATIONS EXPECTED | `gridpulse_incident_recovery_seconds` is a distribution summary registered when the first incident is **resolved**. Controlled event: a station with an OPEN `STATION_OUTAGE` incident heartbeats again, the incident resolves, the metric gains observations (`tests/integration/obs_controlled_events.py`, `obs-controlled-events-20261122T190107Z.json`). |
| Reconciliation findings (`gp-resilience-chaos`) | **INVALID QUERY** (label mismatch) **and** no observations expected | The query grouped `by (rule)` but the metric is tagged `check`. Query fixed to `by (check)`. Controlled event: a short-lived reservation for a non-existent session is an orphan; the reconciler reported `R1_ORPHAN_RESERVATION` and repaired it. |
| Simulator HTTP requests, HTTP errors, telemetry/s, active sessions (4 panels) | VALID; **SCRAPE FAILURE** in the containerised Prometheus | The simulator exposes metrics only while it runs (`--metrics-port 9108`) and the compose Prometheus config had no job for it. Job `gridpulse-simulator` (`host.docker.internal:9108`) added to `prometheus.compose.yml`; the four panels return data while a simulation runs. |
| Dead letters (`gp-kafka-processing`) | VALID BUT NO OBSERVATIONS EXPECTED | `gridpulse_dlq_messages_total` exists after the first dead-lettered record; produced by `tests/integration/real_dlq.py` (PASS, `real-dlq-20261122T190321Z.json`). |
No query was changed merely to make it non-empty; the one real defect was the label mismatch.

## 2. Prometheus targets
All service targets (7 services, gateway :8090, Eureka) are scraped; the simulator target is up only while a simulation runs. Gateway actuator is on the management port, not the public one.

## 3. Distributed tracing
Command: `python tests/integration/real_trace.py` (a session is started through the gateway with a W3C `traceparent` of our choosing; Tempo is then asked for that trace id).

| Run | Result |
|---|---|
| Containers, before the fix (`real-trace-20261122T190458Z.json`) | PASS: 7 services, 15 spans, 11 Kafka consumer spans. **Missing:** service-to-service REST spans. |
| Containers, after the fix (`real-trace-20261122T192227Z.json`, trace id `be7aa9e932ba44448e4efcfe9a64f721`) | PASS: 7 services, **21 spans**. |

Spans in the verified trace: gateway (`HTTP POST`, Redis rate limiter `evalsha`, `http post`); Session (`http post /api/v1/sessions`, Kafka consumer `gridpulse.allocation.events.v1 process`, REST client `http post` for confirm); Allocation (Kafka consumer, REST client `http post` for reserve and claim); Grid (`http post /api/v1/reservations`, `.../{reservationId}/confirm`, Kafka consumer); Station (`http post /api/v1/chargers/{chargerId}/claims`, Kafka consumer); Metering and Incident (Kafka consumers).

**Defect found and fixed:** the Person 1 REST clients used a bare `new RestTemplate()` without an `ObservationRegistry`, so they produced no client span and sent no `traceparent`; Grid's and Station's server spans started separate traces. The registry is now injected (`GridCapacityClient`, `StationClient`, `GridConfirmClient`).

**By design, not instrumented:** Kafka *producer* spans. Events are published by the outbox relay on another thread; the writer stores the current `traceparent` with the row and the relay sends it as a record header, so the consumer span is a child of the originating span. The "send" itself has no span. Documented, not a defect.

Correlation: every charging/allocation/grid event of a workflow carries the session id as `correlationId` (asserted per session by `real_flow.py`); `X-Correlation-Id` is generated/kept by the gateway.

**Deployment finding:** Tempo's 512 MB container limit was OOM-killed (`OOMKilled=true`, exit 137) in both the dev and the isolated stack; the limit is now 1 GB.

## 4. Grafana screenshots
Script: `frontend/e2e/grafana-shots.mjs` (headless Edge via puppeteer-core, password from the environment only). **BLOCKED in this environment:** with ~0.4 GB of host RAM free, headless Edge produced no output and the launch failed (`msedge --headless --dump-dom about:blank` printed nothing). Earlier in the project the UI end-to-end screenshots (`docs/progress/evidence/ui/`) were captured successfully, so the tool works when memory is available. Grafana rendering is therefore verified through query validation and provisioning, not through images.

## 5. Not verified
Dashboard visual correctness (no images), Tempo retention behaviour, trace sampling below 100 %.
