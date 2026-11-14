# Experiment 6 - Recovery and Consistency Testing

Owner: Person 2 (P2-16 orchestration) with Person 1's checker library (P1-14). Shared definitions: [results-template](results-template.md). Invariants: [05 §1](../architecture/05-consistency-and-transactions.md).

## 1. Objective
After restarts, crashes, duplicate events and replays, prove with automated checks that the system converges to a consistent state and that no safety invariant was violated at any sampled moment.

## 2. Hypothesis
H1 no committed over-allocation: INV-1 holds at every sample (sampled every 500 ms during the run via `/feeders/{id}/audit`). H2 no duplicate active reservations (INV-2) or claims (INV-3). H3 no invalid session transition (INV-5: every row in `session_transitions` is in the allowed table). H4 no accepted request lost (INV-7): the set of session ids returned by `202` equals the set queryable afterwards. H5 duplicates are absorbed (INV-8): replaying events changes nothing. H6 dependent state converges within **120 s** (target to be measured).

## 3. Environment / Preconditions
As Experiment 5. Checker library running as a sidecar sampler for the whole run.

## 4. Test cases (each repeated 3 times, seeds recorded)

| ID | Scenario | Assertion focus |
|---|---|---|
| RC-01 | Kill every service one at a time (rolling) during active load, restart each | H1-H4, H6 |
| RC-02 | Kill Allocation between claim and reserve (use a fault-injection hook/`tc` of timing or kill at a precise log marker) | idempotent retry: one reservation, one claim per session |
| RC-03 | Kill Grid after commit, before outbox publish | events published after restart; consumers converge; no double release |
| RC-04 | Kill Session between confirm and commit | re-drive confirms (200 idempotent); no stuck RESERVED > 2 min |
| RC-05 | Duplicate event injection: replay N random events from each topic with `x-replay=true` | H5: state identical (hash of canonical state before/after) |
| RC-06 | DLQ: publish poison message, verify DLQ, fix, replay via `POST /dlq/{topic}/replay` | partition not blocked; replay once; ledger works |
| RC-07 | Offset reset: reset `allocation-service` group to earliest while running | read models identical afterwards; no duplicate allocations |
| RC-08 | Capacity reduction then kill Session during curtailment events | sessions end in PAUSED/WAITING consistent with reservations; INV-1 sampled throughout |
| RC-09 | Postgres restart of one database container is not possible (shared server): restart whole Postgres | services reconnect; readiness flips and recovers; no partial state |
| RC-10 | Reconciliation: inject an orphan (create reservation via API for a non-existent session; claim for terminal session) and run R1/R3 | repaired via owner APIs; findings recorded; second run clean |

## 5. Procedure
Per case: steady load (simulator scenario 1) -> baseline checker run -> inject -> convergence wait -> checkers (full) -> reconciliation run (expect zero repairs unless the case injects orphans) -> record.

## 6. Metrics
Checker verdicts with timestamps; max sampled `committed - capacity` (must be <= 0); count of duplicate-ignored events; time to convergence; reconciliation findings; DLQ counts; incident timeline (`incident_recovery_seconds`).

## 7. Success criteria
All RC cases pass in 3/3 runs; any checker failure is a defect with a linked issue and a regression test in the owning service.

## 8. Expected failure modes
Real bugs: counter drift, lost outbox rows, transition applied twice, stale-event guard missing, read model not rebuilt, double replay.

## 9. Data collection / 10. Result storage / 11. Cleanup
Checker output JSON per case; logs filtered by correlationId for failures; `docs/experiments/results/exp6-recovery/<ts>-RC-xx-run<N>/`. Cleanup as Experiment 5.

## 12. Operational procedures exercised (also documented here for operators)
- **Replay DLQ:** `POST /api/v1/dlq/{topic}/replay {partition, fromOffset, maxRecords}`; verify `GET /replays/{id}`.
- **Rebuild a read model / reprocess:** stop the consumer service, `scripts/kafka-reset-offsets.sh <group> <topic> earliest` (P2-12), start; safe because of idempotency; retention (7 d) bounds history.
- **Manual reconciliation:** `POST /api/v1/reconciliation/runs {dryRun:true}` then without dry-run.

Offset reset helper: `bash scripts/kafka-reset-offsets.sh GROUP TOPIC earliest` previews the reset; append `--execute` to apply it. The named group must be inactive (Kafka enforces this). Service groups are protected and require `--allow-service-group`; use an isolated `chaos-*` group for rehearsal. Resetting offsets replays retained records, so verify consumer idempotency first. RC-07 remains integration-dependent for Allocation.
