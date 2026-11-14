# Person 2 implementation handoff

This is the contract-level local implementation of Vehicle, Station, Metering and Incident & Recovery, plus the simulator and messaging/recovery tooling. Grid, Allocation and Charging Session are Person 1 dependencies and are represented locally by [stubs](../../tests/stubs/p1_stubs.py); no result here verifies their real implementations. The [current status](../progress/person2-status.md) and [continuation handoff](../progress/CODEX-HANDOFF.md) record evidence and outstanding work.

## Service interfaces

All APIs are under `/api/v1`; the authoritative request and response schemas are in [OpenAPI](../contracts/openapi/). Vehicle (:8081) supports registration, list, get and update at `/vehicles`. Station (:8082) supports station registration, list, get, heartbeat and online/offline, charger get/fault/recover, and claims/list/release. Metering (:8086) exposes `/metering/readings`, `/metering/sessions/{sessionId}/summary` and `/metering/feeders/{feederId}/load`. Incident (:8087) exposes `/incidents`, resolution, `/reconciliation/runs`, `/dlq`, DLQ replay and replay status. Each also exposes actuator health and Prometheus metrics.

Vehicle emits registered/updated events. Station emits station and charger events and consumes session lifecycle and telemetry-silence incident events. Metering consumes raw telemetry and session lifecycle and emits progress. Incident consumes station, grid, session and progress events, emits incident events, reconciles via owner APIs and handles DLQ replay. See [Kafka pipeline](kafka-pipeline.md) for topic names, keys, groups and recovery.

Vehicle, Station and Metering each have `V1__init.sql`; Incident has `V1__init.sql` and `V2__subject_state.sql`. Each owns its database. Meter readings are partitioned by measurement time; delivered energy is the maximum cumulative reading, not a sum. Station suppresses heartbeat timeout detection for one full timeout on startup. Incident guards subject events by event time and requires two consecutive reconciliation observations before automatic repair where supported.

## Configuration and local operation

Common configuration includes `DB_URL`, `DB_USER`, `GP_DB_PASSWORD`, `POSTGRES_PORT`, `KAFKA_BOOTSTRAP`, `EUREKA_ENABLED`, `EUREKA_URL` and `OTLP_TRACES_ENDPOINT`. Station and Metering use `REDIS_HOST` and `REDIS_PORT`; Station uses `HEARTBEAT_TIMEOUT_SEC`, Metering uses `PROGRESS_MIN_INTERVAL_MS` and `RETENTION_DAYS`. Incident uses `TELEMETRY_SILENT_AFTER_SEC`, `TELEMETRY_COOLDOWN_SEC`, `ESCALATION_AFTER_SEC`, `RECONCILIATION_ENABLED`, `RECONCILIATION_INTERVAL_MS`, `GRID_URL`, `SESSION_URL` and `STATION_URL`. Defaults are in each service's `application.yml`. Eureka is disabled by default and has not been tested enabled.

Use Git Bash on Windows: `bash scripts/infra-up.sh`, then `bash scripts/p2-up.sh --build --fast`; `python tests/integration/p2_smoke.py` exercises the local stub-backed stack. Stop local service processes with `bash scripts/p2-down.sh`. The local machine requires PostgreSQL port 5433 and Redis 6380 due to other projects; do not stop those projects. The Windows Maven wrapper uses JDK 25 targeting Java 21. See [local setup](local-setup.md).

Install the simulator from `simulator/`, then use `python -m gridpulse_sim validate scenarios/smoke.json`, `plan`, `run`, or `load --help`; `run --metrics-port 9108` enables live metrics. Its seeded plan is reproducible; runtime responses are not. See [simulator README](../../simulator/README.md).

## Verification and integration

Current evidence, exact commands, pass counts and outstanding failures are in [Person 2 status](../progress/person2-status.md). The Station, Metering and Incident kill experiments passed locally against stubs. Subsequent smoke runs found pre-existing open telemetry-silence and dead-letter incidents. The Station transaction fix passed its integration suite, and the retained dead letter was replayed and acknowledged; the historical telemetry-silence state still needs investigation. Do not interpret a stub-backed check as verification of real Grid, Allocation or Session. Integrating Person 1 requires contract review, Eureka/gateway verification, real end-to-end flows and consistency/recovery checks. Performance and soak claims require dedicated experiments. Docker service images and several final verification and documentation tasks remain outstanding.
