# ADR-0018: Serialize outbox relays with an advisory lock

- Status: Accepted for Person 2 messaging; amends [ADR-0007](0007-transactional-outbox-polling.md).
- Date: 2026-11-14

## Decision
The relay takes a PostgreSQL transaction-level advisory lock using `pg_try_advisory_xact_lock` before selecting and publishing rows, rather than using `FOR UPDATE SKIP LOCKED`. The outbox payload stores the complete event envelope. This serializes relays per database to avoid overtaking earlier events for the same key.

## Consequences
Only one relay per database publishes at a time, bounding throughput. Delivery remains at least once: a crash after Kafka publication and before the database commit can cause redelivery, so consumers must remain idempotent.
