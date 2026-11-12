# ADR-0008: Metering on plain PostgreSQL with range partitioning

- Status: **Accepted** (2026-11-13, initial architecture; amend by a new ADR, do not rewrite history)
- Deciders: Person 1, Person 2 (to be confirmed by both at the first sync - see [open-decisions](open-decisions.md) OD-00)

## Context
Choice between PostgreSQL, TimescaleDB, or a dedicated TSDB for meter readings.

## Decision
Plain PostgreSQL 17, daily range partitions, batch `INSERT ... ON CONFLICT DO NOTHING`, retention by dropping partitions. Revisit only if Experiment 3 shows the ingest path as the bottleneck.

## Alternatives considered
TimescaleDB (compression, continuous aggregates; extra image/extension, Testcontainers complexity); InfluxDB/ClickHouse (new technology to learn and operate).

## Rationale
Simplest thing that meets the requirement; one fewer technology.

## Consequences
Large-scale analytics would be slower; accepted. Volume numbers are planning assumptions until measured.
