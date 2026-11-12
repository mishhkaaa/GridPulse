# ADR-0010: Redis only for ephemeral, rebuildable state

- Status: **Accepted** (2026-11-13, initial architecture; amend by a new ADR, do not rewrite history)
- Deciders: Person 1, Person 2 (to be confirmed by both at the first sync - see [open-decisions](open-decisions.md) OD-00)

## Context
Redis must be justified and must not become a hidden source of truth.

## Decision
Two uses: station heartbeat ZSET (Station), measured feeder load hash (Metering). Never reservations, claims, sessions, idempotency keys or offsets. No persistence. Loss fails safe (no false offlines).

## Alternatives considered
No Redis (heartbeats in PostgreSQL: high write rate for little value); Redis for allocation caching (premature; benchmark first).

## Rationale
Each use matches Redis's strengths (TTL/ZSET, cheap aggregates) and degrades safely.

## Consequences
One more container (192 MB); two code paths for 'Redis down'.
