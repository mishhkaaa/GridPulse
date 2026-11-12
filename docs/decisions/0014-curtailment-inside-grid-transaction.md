# ADR-0014: Capacity curtailment executes inside the Grid transaction

- Status: **Accepted** (2026-11-13, initial architecture; amend by a new ADR, do not rewrite history)
- Deciders: Person 1, Person 2 (to be confirmed by both at the first sync - see [open-decisions](open-decisions.md) OD-00)

## Context
When capacity drops below commitments, INV-1 must hold immediately, not eventually.

## Decision
The reduction transaction itself lowers or revokes reservations (priority order, never below `minKw` first) before the new capacity commits, then publishes events. Grid receives `priority` and `minKw` with each reservation for this purpose.

## Alternatives considered
Grid emits an over-commitment event and Allocation fixes it later (violates INV-1 for a window); Allocation chooses victims (Grid would no longer be authoritative).

## Rationale
Books never show a violation; deterministic and unit-testable policy.

## Consequences
Grid contains a small policy (priority ordering). Physical load can lag the books for seconds; measured and reported, not hidden.
