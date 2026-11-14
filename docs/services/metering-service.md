# Metering Service

| | |
|---|---|
| Owner | **Person 2** (reviewer: Person 1) |
| Port / DB | 8086 / `metering_db` (role `gp_metering`) + Redis |
| Contract | [OpenAPI](../contracts/openapi/metering-service.yaml) |
| Directory | `services/metering-service/` |

## 1. Purpose
High-volume telemetry ingestion and energy accounting. It must be allowed to **fall behind without affecting charging decisions**, and recover by catching up.

## 2. Responsibilities
Consume `meter.reading.recorded` (batch listener, bulk idempotent insert); maintain `session_meter_state` (latest values, cumulative energy, gaps); emit rate-limited `meter.progress.updated`; maintain session context from `charging.started|paused|resumed|completed|failed|cancelled`; serve read APIs; maintain Redis measured feeder load and expose it as gauge `gridpulse_metered_feeder_load_kw{feeder}`; partition management and retention. Metering does **not** know feeder capacity: the physical-overshoot figure is derived in Grafana as `gridpulse_metered_feeder_load_kw - gridpulse_feeder_capacity_kw` (no extra dependency).

## 3. Non-responsibilities
Deciding completion (Session decides from progress); billing; correcting bad data; REST ingestion (telemetry is Kafka-only).

## 4. Independence / monolith note
Independent: write volume orders of magnitude above the rest; different scaling and storage tuning; the chaos experiment relies on it failing alone. A monolith would write readings into the session DB and hurt transactional workloads.

## 5. Data - [04 §2.6](../architecture/04-data-architecture.md), [§5](../architecture/04-data-architecture.md)
`meter_readings` (daily range partitions, PK `(session_id, seq, measured_at)`), `session_meter_state`, `outbox_events`, `processed_events`. Redis: HASH `load:{feederId}`.

## 6. REST
`GET /metering/readings`, `GET /metering/sessions/{id}/summary`, `GET /metering/feeders/{id}/load`.

## 7. Events
| Publishes (`gridpulse.metering.progress.v1`, key `sessionId`) | Consumes (group `metering-service`) |
|---|---|
| `meter.progress.updated` | `meter.reading.recorded` (`gridpulse.telemetry.raw.v1`); `charging.started|paused|resumed|completed|failed|cancelled` |

## 8. Behaviour details
- **Idempotency & gaps:** `INSERT ... ON CONFLICT DO NOTHING` uses `(session_id, seq, measured_at)` because the table is range-partitioned; retransmissions must retain their original measurement timestamp. Partitions are created on demand, with no default partition. Cumulative session energy uses `MAX`, never a sum of readings. Invalid readings are individually dead-lettered; valid batches retry with capped backoff. Latest state follows sequence rather than arrival order.
- **Unknown session context** (reading arrives before `charging.started` consumed): accept and store the reading, park the progress emission until context exists (cross-topic ordering is not guaranteed).
- **Readings after terminal state:** stored (late data), flagged, no progress events.
- **Progress rate limit:** at most one `meter.progress.updated` per session per `metering.progress.min-interval-sec` (default 2 s wall) plus always on the first reading and on SoC >= target - keeps downstream volume independent of telemetry volume.
- **Backpressure:** batch listener (`max.poll.records` 500), bulk insert in one TX, pause container if Hikari pending > threshold; lag is observable.

## 9. Failure scenarios and recovery
| Scenario | Behaviour |
|---|---|
| Metering killed | lag grows (24 h retention); sessions do not complete; Incident raises TELEMETRY_SILENT; on restart drains backlog, progress catches up, completion resumes; **no duplicate energy** (unique key) |
| DB slow | consumer pauses, lag visible, no loss |
| Poison reading (schema violation) | DLQ after retries, partition continues |
| Redis down | `stale=true` load endpoint; ingestion unaffected |
| Partition missing for a timestamp | pre-created +2 days; if absent, create on demand and retry batch once |

## 10. Idempotency / Security / Metrics / Health
Natural key `(session_id, seq)`; context events by `eventId`. Security none. Metrics: `gridpulse_meter_readings_ingested_total`, `_duplicate_total`, `_meter_gaps_total`, `_telemetry_ingest_lag_seconds`, batch size/duration histograms, consumer lag. Readiness: DB + Kafka.

## 11. Tests
**Unit:** gap detection; progress rate limiter; parking logic; SoC/energy monotonic checks.
**Integration (Testcontainers PG, Redis, Kafka):** 10 000 readings with 20 % duplicates -> exact row count and energy; kill consumer mid-batch -> no loss/duplication after restart; reading before context; late data after completion; partition rollover at midnight (clock injected); Redis down; throughput smoke test (documented number is a measurement, not a requirement).

## 12. Definition of Done
Ingest idempotency proven; backlog-drain test; read APIs conformant; retention/partition job tested; metrics and Kafka dashboard panels; docs/status updated; throughput figure recorded in `docs/experiments/` only if actually measured.
