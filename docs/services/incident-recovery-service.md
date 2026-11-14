# Incident & Recovery Service

| | |
|---|---|
| Owner | **Person 2** (reviewer: Person 1) |
| Port / DB | 8087 / `incident_db` (role `gp_incident`) |
| Contract | [OpenAPI](../contracts/openapi/incident-recovery-service.yaml) |
| Directory | `services/incident-recovery-service/` |

## 1. Purpose
Observe, record and **converge** the system after failures: incident lifecycle, cross-service reconciliation (R1-R5, [05 §7](../architecture/05-consistency-and-transactions.md)), DLQ inspection/replay, and the measurement of recovery time.

## 2. Responsibilities
- Open/resolve incidents from events (table below), exactly one open incident per `(type, subject)`.
- Detect `TELEMETRY_SILENT` (no `meter.progress.updated` for a CHARGING session > N s wall) and `SESSION_STUCK`; publish `incident.created|resolved`.
- Run reconciliation (scheduled + on demand), repairing **only through owner APIs**; store findings.
- Monitor DLQ topics (`CONSUMER_DLQ` incident when count grows), replay on request.
- Record `time_to_recover_sec` and expose `gridpulse_incident_recovery_seconds`.

## 3. Non-responsibilities
Writing other services' data directly; business decisions; restarting processes (the chaos scripts restart; Incident observes).

## 4. Independence / monolith note
Independent so it keeps working while others are down (it must observe their failure); in a monolith this would be a scheduled job that dies with the app. It is also where the recovery-time evidence for Experiments 5/6 is produced.

## 5. Incident rules

| Trigger (consumed) | Incident | Severity | Auto-resolve on |
|---|---|---|---|
| `station.offline` | `STATION_OUTAGE` (subject stationId) | HIGH | `station.online` |
| `charger.faulted` | `CHARGER_FAULT` (chargerId) | MEDIUM | `charger.recovered` |
| `grid.capacity.changed` with `newCapacityKw < previousCapacityKw` | `CAPACITY_REDUCTION` (feederId) | HIGH (CRITICAL if curtailment revoked sessions) | a later change restoring >= previous capacity |
| no progress for a CHARGING session | `TELEMETRY_SILENT` (chargerId) | MEDIUM | progress resumes |
| `charging.failed` (reason INTERNAL/STATION_FAILURE) or R5 finding | `SESSION_STUCK` (sessionId) | MEDIUM | session terminal |
| DLQ growth | `CONSUMER_DLQ` (topic) | HIGH | DLQ drained/replayed |
| R1/R3 repaired or R4 mismatch | `RESERVATION_ORPHAN` (reservationId / feederId) | LOW (repaired) / CRITICAL (R4) | repaired / manual |

## 6. Data - [04 §2.7](../architecture/04-data-architecture.md)
`incidents` (unique open per `(type, subject_id)`), `reconciliation_runs/_findings`, `dlq_replays`, `replayed_records`, `session_liveness`, `outbox_events`, `processed_events`.

The open-incident and single-running-reconciliation constraints are enforced by partial unique indexes. `V2__subject_state.sql` guards against stale station and charger events using event time; event-driven incident timestamps use event time. Systemic telemetry silence opens one TOPIC incident, while charger-specific silence uses a cooldown/probe. Repairs require two consecutive observations, and R4 is never automatically repaired. Replay records are tracked in a ledger; replay is still at least once and consumers must be idempotent.

## 7. REST
`GET /incidents`, `GET /incidents/{id}`, `POST /incidents/{id}/resolve`, `POST/GET /reconciliation/runs`, `GET /reconciliation/runs/{id}`, `GET /dlq`, `POST /dlq/{topic}/replay`, `GET /replays/{id}`.

## 8. Events
| Publishes (`gridpulse.incident.events.v1`, key `incidentId`) | Consumes (group `incident-recovery-service`) |
|---|---|
| `incident.created`, `incident.resolved` | `station.offline|online`, `charger.faulted|recovered`, `grid.capacity.changed`, `charging.started|paused|failed`, `meter.progress.updated`; DLQ topics (admin client / consumer for counts) |

## 9. Dependencies
Sync (reconciliation only): Grid, Session, Station public APIs; each with timeout 2 s, 1 retry, breaker. If a dependency is down the finding is `FAILED` and re-tried next run (no repair on partial information). Kafka, PostgreSQL.

## 10. Failure scenarios and recovery
| Scenario | Behaviour |
|---|---|
| Incident service killed during an outage | on restart it replays missed events from committed offsets (incidents opened late; `openedAt` uses event `occurredAt`) and reconciliation covers any gap |
| Two replicas run reconciliation | advisory lock; second returns 409 |
| Repair call times out | recorded `FAILED`; idempotent repair retried next run |
| False positive due to in-flight events | repair only after two consecutive observations |
| Replay of already replayed record | ledger skip |
| Telemetry silent but Metering is the one down | incident still correct; resolves when progress resumes |

## 11. Idempotency / Security / Metrics / Health
Unique-open index makes incident creation idempotent; consumers by `eventId`; replay ledger by `(topic, partition, offset)`. Security: admin endpoints open in MVP. Metrics: `gridpulse_incidents_open{type}`, `_incidents_total{type}`, `_incident_recovery_seconds{type}`, `_reconciliation_findings_total{check,outcome}`, `_dlq_messages_total{topic}`. Health: readiness = DB + Kafka (dependencies **not** included).

## 12. Tests
**Unit:** rule table (event -> incident open/resolve), de-dup, two-observation rule, finding classification.
**Integration:** Testcontainers PG + Kafka + WireMock for owners: each rule end to end; R1-R5 with stubbed inconsistent data -> exact repair calls (and dry-run makes none); concurrent runs; DLQ replay with ledger; telemetry-silent flow produces `incident.created` that Station reacts to (contract test with Station stub); recovery-time measurement.
**System:** used by `tests/consistency` and `tests/chaos`.

## 13. Definition of Done
All rules + R1-R5 implemented and tested; repairs go only through owner APIs (arch test: no JDBC access except own DB); recovery-time metric exposed; dashboards; docs/status updated.
