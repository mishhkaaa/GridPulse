# ADR-0013: One Kafka topic per aggregate stream, JSON without a schema registry

- Status: **Accepted** (2026-11-13, initial architecture; amend by a new ADR, do not rewrite history)
- Deciders: Person 1, Person 2 (to be confirmed by both at the first sync - see [open-decisions](open-decisions.md) OD-00)

## Context
Per-key ordering is needed across the event types of one aggregate (e.g. all `charging.*` of a session).

## Decision
Topics group event types by aggregate stream (`session.events`, `grid.events`, ...). Envelope + per-type JSON Schema files in the repo; validated in tests and CI, not by a registry at runtime.

## Alternatives considered
Topic per event type (loses cross-type ordering for an aggregate); Avro/Protobuf + Schema Registry (extra container, tooling, steeper learning).

## Rationale
Ordering where it matters; zero additional infrastructure.

## Consequences
Consumers filter by `eventType` header; schema validation at runtime is the producer's unit-test responsibility; an incompatible producer can still publish garbage (consumers DLQ it).
