# ADR-0009: Telemetry enters via Kafka from simulated devices

- Status: **Accepted** (2026-11-13, initial architecture; amend by a new ADR, do not rewrite history)
- Deciders: Person 1, Person 2 (to be confirmed by both at the first sync - see [open-decisions](open-decisions.md) OD-00)

## Context
Need a high-volume ingestion path that exercises Kafka throughput, lag and backpressure.

## Decision
The simulator, acting as charger hardware, produces `meter.reading.recorded` directly to `gridpulse.telemetry.raw.v1`. Metering owns the schema and consumes it; Metering republishes a rate-limited `meter.progress.updated`. No REST ingestion.

## Alternatives considered
REST batch ingestion into Metering (simpler for clients, hides Kafka); gateway-side Kafka producer (extra component).

## Rationale
Realistic IoT pattern; decouples device rate from processing rate; gives meaningful lag metrics.

## Consequences
The simulator needs a Kafka client and is trusted to produce valid events (invalid ones are DLQ'd). The 'producer must be a business service' rule has this one explicit exception.
