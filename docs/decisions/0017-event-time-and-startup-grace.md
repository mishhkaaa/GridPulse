# ADR-0017: Guard event time and station restart liveness

- Status: Accepted for Person 2 services.
- Date: 2026-11-14

## Context and decision
Kafka delivery is at least once and events can arrive out of order. Incident persists a subject event-time guard and ignores stale station and charger events. Incident timestamps for event-driven openings and resolutions use event time. Station suppresses heartbeat timeout detection for one full timeout after its process starts, allowing fresh heartbeats before stale Redis scores can produce false offline events.

## Consequences
The guard prevents older replayed events from reversing newer subject state, but depends on meaningful producer timestamps. The startup grace delays detection of a genuinely offline station after restart. The grace was introduced after a station-kill experiment exposed false offline transitions; verification of the revised chaos experiment is tracked separately in the progress log.
