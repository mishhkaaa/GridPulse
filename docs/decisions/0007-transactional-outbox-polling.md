# ADR-0007: Transactional outbox with a polling publisher

- Status: **Accepted** (2026-11-13, initial architecture; amend by a new ADR, do not rewrite history)
- Deciders: Person 1, Person 2 (to be confirmed by both at the first sync - see [open-decisions](open-decisions.md) OD-00)

## Context
State change and event publication must be atomic without distributed transactions.

## Decision
Each service writes `outbox_events` in the same TX as its state; a scheduled relay (200 ms) publishes oldest rows (`FOR UPDATE SKIP LOCKED`, per-key order), then marks them published. Implemented once in the `messaging` package of `libs/gridpulse-platform`, tables are per service.

## Alternatives considered
Dual write (loses events on crash); Debezium CDC (best latency, but Kafka Connect + replication slots are heavy for two students); Kafka transactions (do not include PostgreSQL).

## Rationale
Feasible in a few days, easy to test, explains the pattern clearly.

## Consequences
Added latency (~100-300 ms), polling load on PostgreSQL, duplicates after relay crash (handled by consumers). Telemetry bypasses the outbox.
