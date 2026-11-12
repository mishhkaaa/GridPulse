# ADR-0005: Hybrid communication: three synchronous calls, everything else events

- Status: **Accepted** (2026-11-13, initial architecture; amend by a new ADR, do not rewrite history)
- Deciders: Person 1, Person 2 (to be confirmed by both at the first sync - see [open-decisions](open-decisions.md) OD-00)

## Context
Some steps need an authoritative answer before proceeding (capacity, exclusivity); most reactions can lag.

## Decision
Synchronous REST only for: reserve (Allocation->Grid), claim (Allocation->Station), confirm (Session->Grid) plus reconciliation. All other interactions are Kafka events. Choreography for the lifecycle, no central orchestrator service.

## Alternatives considered
All-async (reserve via events): more decoupled but capacity answer arrives late and failure handling becomes timeouts-by-convention; all-sync: tight runtime coupling and cascading failure; central saga orchestrator service: extra service for little benefit at this size.

## Rationale
Safety-critical decisions are immediate and bounded by timeouts/breakers; the rest benefits from replay, buffering and independent failure.

## Consequences
Two communication styles to test; Allocation has partial-failure compensation (claim/reserve) that is bounded by TTLs.
