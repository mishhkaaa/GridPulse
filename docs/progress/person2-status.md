# Person 2 Status

Owner: Person 2. Update after each working session. Never write "tests pass" unless you ran them; paste the command.

## Task board (IDs from [person2-plan](../development/person2-plan.md))

| Task | State | Notes / evidence |
|---|---|---|
| SH-01 review of architecture | not started | |
| SH-02 baseline verification (Kafka/OTel part) | not started | |
| P2-01 Vehicle Service | not started | |
| P2-03 messaging library | not started | |
| P2-02 Station Service | not started | |
| P2-04 Station liveness | not started | |
| P2-05 Metering ingest | not started | |
| P2-06 Metering progress/API | not started | |
| P2-07 Simulator core | not started | |
| P2-08 Simulator physics/telemetry | not started | |
| P2-09 Scenario library | not started | |
| P2-10 Incident core | not started | |
| P2-11 Reconciliation R1-R5 | not started | |
| P2-12 DLQ replay + offset tooling | not started | |
| P2-14 Kafka dashboard | not started | |
| P2-15 Chaos tooling (Exp 5) | not started | |
| P2-16 Recovery validation (Exp 6) | not started | |
| P2-17 Soak runner (Exp 4) | not started | |
| P2-18 Chaos dashboard | not started | |
| SH-03..SH-12 (P2 shares) | not started | |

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
