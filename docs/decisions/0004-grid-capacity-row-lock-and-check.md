# ADR-0004: Grid capacity: per-feeder row lock + counter + CHECK constraint

- Status: **Accepted** (2026-11-13, initial architecture; amend by a new ADR, do not rewrite history)
- Deciders: Person 1, Person 2 (to be confirmed by both at the first sync - see [open-decisions](open-decisions.md) OD-00)

## Context
Concurrent reservations must never exceed a feeder's limit (INV-1).

## Decision
Serialize writers per feeder with `SELECT ... FOR UPDATE` on the `feeders` row; maintain `reserved_kw` counter; DB `CHECK (reserved_kw <= capacity_kw)`; reservations unique on `request_id`; capacity reduction curtails in the same transaction. Details: [05 §2](../architecture/05-consistency-and-transactions.md).

## Alternatives considered
Optimistic locking with retries (wasteful under contention, correctness depends on retry code); `SERIALIZABLE` isolation (correct but abort storms and subtle retry requirements); advisory locks (same effect as row lock, less visible); Redis counter/Lua (violates 'Redis is not authoritative'); compute `SUM()` on every request without a counter (O(n) per request).

## Rationale
The simplest mechanism whose correctness argument fits on a page; defence in depth via CHECK; cheap to test with a concurrency test.

## Consequences
A hot feeder is a serialization point (measured via `reservation_lock_wait_seconds` in Experiment 3). Counter can drift if buggy -> audit endpoint + reconciliation R4.
