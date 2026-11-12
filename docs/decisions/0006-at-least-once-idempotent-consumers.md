# ADR-0006: Kafka at-least-once with idempotent consumers (no exactly-once claim)

- Status: **Accepted** (2026-11-13, initial architecture; amend by a new ADR, do not rewrite history)
- Deciders: Person 1, Person 2 (to be confirmed by both at the first sync - see [open-decisions](open-decisions.md) OD-00)

## Context
Kafka's idempotent producer and transactions do not make cross-system (Kafka + PostgreSQL) processing exactly-once.

## Decision
Producers `acks=all` + idempotence; consumers commit offsets after the DB transaction; every effect is idempotent via `processed_events(consumer,event_id)` in the same TX plus state-guarded transitions; poison messages go to `<topic>.dlq`.

## Alternatives considered
Kafka transactions + `read_committed` end to end (does not cover the DB write); relying on offsets alone (duplicates after crash).

## Rationale
Honest, testable semantics; the chaos experiment demonstrates duplicate handling.

## Consequences
Every consumer needs the dedupe table; slight storage overhead (14-day retention).
