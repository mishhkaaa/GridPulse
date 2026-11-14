# Person 2 Status

Owner: Person 2. Update after each working session. Never write "tests pass" unless you ran them; paste the command.

## Task board (IDs from [person2-plan](../development/person2-plan.md))

| Task | State | Notes / evidence |
|---|---|---|
| SH-01 / SH-02 | partial | Architecture reviewed; local P2 runtime works, Eureka enabled and tracing remain unverified. |
| P2-01 Vehicle | implemented | Contract-level local tests; Person 1 integration pending. |
| P2-02 / P2-04 Station and liveness | implemented | Startup grace added after restart experiment found false offline transitions. |
| P2-03 messaging | implemented | Transactional outbox, idempotency, retries and DLQ. |
| P2-05 / P2-06 Metering | implemented | Local tests; real Session integration pending. |
| P2-07..09 Simulator | implemented | Seeded plans, physics, scenarios and metrics; performance experiments pending. |
| P2-10 / P2-11 Incident and reconciliation | implemented | Owner API integration with real services pending. |
| P2-12 replay and offset tooling | partial | DLQ replay and guarded offset reset implemented; real service replay remains pending. |
| P2-14 / P2-18 dashboards | partial | Dashboards provisioned in Grafana and Prometheus series queried; visual rendering remains unverified because the browser host was unavailable. |
| P2-15 Chaos tooling | partial | Local Station, Metering, Incident, Kafka pause, duplicate, out-of-order and consumer-resume scenarios passed; Allocation harness remains pending. |
| P2-16 recovery validation | partial | Offline tests and local checks exist; real integration pending. |
| P2-17 soak runner | pending | Soak experiment not run. |
| SH-03..SH-12 | partial | See handoff for remaining shared work and Person 1 ownership. |

## Log
- 2026-11-13: Initialization session (Claude Code, on behalf of Person 2) produced the architecture, contracts, infrastructure skeleton and verified the compose stack locally. Nothing committed or pushed.

## Blockers / questions for Person 1
- OD-00: please review ADR-0001..0015 and the Grid/Session/Allocation service docs, especially [05](../architecture/05-consistency-and-transactions.md).

## 2026-11-14 continuation
- Added offline recovery-helper tests: `python -m pytest -q tests/consistency/recovery/test_checks_offline.py` -> 3 passed.
- Added `scripts/kafka-reset-offsets.sh`: previews by default, protects service groups, and relies on Kafka's inactive-group enforcement. Verified the protected-group refusal and preview and execution for the isolated `chaos-reset-verification` group against `gridpulse.telemetry.raw.v1`.
- The earlier board above is stale; see [CODEX-HANDOFF](CODEX-HANDOFF.md) for the implementation inventory and previously reported results. Real Person 1 services remain unavailable for integration verification.
- `python scripts/validate-contracts.py` -> OK: 23 schemas/examples, 8 OpenAPI specs, 12 scenarios, 356 relative links.
- `python tests/consistency/recovery/checks.py` against the local stack -> 5 PASS (2 Person 2, 3 stub), 0 FAIL, 1 PENDING (session transitions endpoint unavailable). These stub results do not verify Person 1's services.
- Recorded ADRs 0016-0018 for JDBC/Flyway, event-time and restart grace, and the advisory-lock outbox relay.

- `python tests/chaos/chaos.py run station-kill --duration-sec 20 --confirm-destructive` -> 7 PASS, 0 FAIL, 0 PENDING against local Person 2 services and stubs; evidence [station-kill](evidence/20261114T041426Z-station-kill.json). The prior run found false offline transitions; the startup-grace fix passed this rerun.
- Follow-up `python tests/integration/p2_smoke.py` -> 31/32 PASS, 1 FAIL; [evidence](evidence/p2-smoke-20261114T041818Z.json). Two open incidents caused the failure and predate this run (2026-11-13): a telemetry-silence incident and one unreplayed incident-topic DLQ record. The DLQ reports `UnexpectedRollbackException` in the Station incident consumer. Investigation found the caught unknown-charger exception crosses a transactional service boundary, marking the enclosing transaction rollback-only; a fix and regression test are in progress.
- `python tests/chaos/chaos.py run metering-kill --duration-sec 20 --confirm-destructive` -> 17 PASS, 0 FAIL, 0 PENDING; [evidence](evidence/20261114T042144Z-metering-kill.json). 874 readings sent and stored; backlog drained and completions resumed.
- `scripts/mvn-quiet.sh services/station-service test` (Git Bash) -> 16 tests, 0 failures/errors, including the new unknown-charger incident regression. The corrected jar has not yet been deployed to the running stack; the retained DLQ record remains unreplayed.
- `python tests/chaos/chaos.py run incident-kill --duration-sec 45 --confirm-destructive` -> 6 PASS, 0 FAIL, 0 PENDING; [evidence](evidence/20261114T042819Z-incident-kill.json). Event-time recovery was 9.776 s versus 9.8 s between station events.
- The post-Metering `python tests/integration/p2_smoke.py` -> 31/32 PASS, same pre-existing incidents; [evidence](evidence/p2-smoke-20261114T042532Z.json).
- Local observability profile started. Prometheus reported four Person 2 targets up and exposed outbox, duplicate, event processing, readings, charger and consumer-lag series; absent Person 1 services/stubs do not expose those targets, and the simulator target is down outside a metrics-enabled run. Grafana provisioned the two Person 2 dashboards after a provisioning reload (API returned 200 for both); visual panel rendering remains unverified.
- A traced Station registration returned 201. Tempo trace `f636b690282d4f199c42d38f8e304aa0` contained Station HTTP and Incident Kafka processing spans; the Station outbox row had matching `traceparent`, `x-correlation-id`, and event correlation ID. This confirms this path locally, not every service flow.
- `python tests/chaos/chaos.py run kafka-pause --duration-sec 20 --confirm-destructive --allow-infra` -> 4 PASS, 0 FAIL, 0 PENDING; [evidence](evidence/20261114T043344Z-kafka-pause.json). The broker was unpaused, 38 acknowledged writes produced 38 events and the backlog drained.
- `python -m pytest -q -p no:cacheprovider --basetemp=.run/pytest-person2-20261114 simulator/tests tests/consistency/recovery/test_checks_offline.py` -> 57 passed. An earlier run hit sandbox permission errors on the Windows temp directory (40 passed, 17 setup errors).
- CI jobs have been drafted and YAML parsed locally, but publication was rejected by automatic approval review because CI is Person 1-led. No GitHub CI result is claimed.
- Post-Kafka smoke `python tests/integration/p2_smoke.py` -> 31/32 PASS, same two historical incidents; [evidence](evidence/p2-smoke-20261114T043446Z.json).
- Rebuilt and restarted local services with the Station fix. Replayed incident DLQ partition 0, offset 0 through `POST /api/v1/dlq/gridpulse.incident.events.v1.dlq/replay`: COMPLETED, 1 republished, 0 skipped, unreplayed count 0. Station's `processed_events` contains event `4b18d233-0dab-4584-b5e3-47d35fa1da55`; its log records the unknown charger without rollback. The separate old telemetry-silence incident references a missing charger and a still-monitored Incident liveness row; it has not been cleared or silently treated as resolved.
- `python tests/chaos/chaos.py run duplicate-delivery` -> 7 PASS; [evidence](evidence/20261114T043900Z-duplicate-delivery.json). `python tests/chaos/chaos.py run out-of-order` -> 4 PASS; [evidence](evidence/20261114T043954Z-out-of-order.json).
- A first `consumer-resume` run consumed all 3,000 records before its crash, so its pass did not exercise a mid-stream failure. The harness now stops its first consumer at 1,050 records and checks the precondition. `python tests/chaos/chaos.py run consumer-resume` -> 4 PASS, all 3,000 recovered, 50 redeliveries; [evidence](evidence/20261114T044109Z-consumer-resume.json).
- Allocation harness execution remains PENDING: automatic approval review rejected the planned action because it can kill Person 1's Allocation service. No real Allocation service has been verified.
- Final Java verification: `.\mvnw.cmd -B -pl libs/gridpulse-test-support,libs/gridpulse-platform,services/vehicle-service,services/station-service,services/metering-service,services/incident-recovery-service -am verify` -> BUILD SUCCESS; platform 16, Vehicle 10, Station 16, Metering 18, Incident 42 tests; 102 total, 0 failures/errors. Services were stopped during the build. Full local log: `.run/logs/mvn-person2-final.log`.
- Final `python tests/integration/p2_smoke.py` after rebuilding -> 25/32 PASS, 7 FAIL; [evidence](evidence/p2-smoke-20261114T044720Z.json). One transport error coincided with a Station Hikari thread-starvation/clock-jump warning and a 48.7 s connection timeout. The run observed multiple station outage incidents and open telemetry-silence incidents. Reconciliation checks failed while a run from the previous process remained `RUNNING`; the service's stale-run cleanup waits ten minutes before failing it. This result is not a successful final smoke test and requires follow-up.
- Visual Grafana inspection was attempted but the browser host was unavailable; API provisioning and metric query checks succeeded, but visual panel rendering is unverified.
- After automatic stale-run cleanup, `python tests/integration/p2_smoke.py` -> 31/32 PASS; [evidence](evidence/p2-smoke-20261114T045349Z.json). Reconciliation checks passed; two open telemetry-silence incidents remained. The newer one belongs to synthetic session `37557d8e-59de-44a4-8f99-65bfd0484327` created by the out-of-order scenario, which previously omitted a terminal event. The older session's origin remains unverified.
- The out-of-order scenario now publishes a terminal event for its synthetic session. `python tests/chaos/chaos.py run out-of-order` -> 4 PASS; [evidence](evidence/20261114T045708Z-out-of-order.json). After the run the Incident consumer lag was zero, its liveness row was absent, and Metering reported the synthetic session FINALIZED. Previously created incidents were not cleared.
