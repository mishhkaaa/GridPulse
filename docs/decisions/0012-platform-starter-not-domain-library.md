# ADR-0012: Small platform library instead of a shared domain model

- Status: **Accepted** (2026-11-13, initial architecture; amend by a new ADR, do not rewrite history)
- Deciders: Person 1, Person 2 (to be confirmed by both at the first sync - see [open-decisions](open-decisions.md) OD-00)

## Context
Outbox relay, idempotent consumer, error handler and correlation filter are non-trivial and identical in all services.

## Decision
`libs/gridpulse-platform`: infrastructure only (no business types, no event DTOs). Two packages with distinct owners: `web` (Person 1: problem-details handler, correlation filter, idempotency-key support) and `messaging` (Person 2: outbox, relay, idempotent listener support, trace-header propagation, DLQ recoverer). Changes need the other developer's review. Until it exists each developer codes against the documented interfaces/DDL (see [parallel-workflow](../development/parallel-workflow.md)).

## Alternatives considered
Copy-paste into seven services (diverging, buggy copies of tricky code); full shared domain-model library (rejected, ADR-0001).

## Rationale
Write the tricky parts once; services stay decoupled in domain terms.

## Consequences
A shared artifact must be versioned and built first (SH-03). Risk: becomes a dumping ground; reviewed for 'infrastructure only'.
