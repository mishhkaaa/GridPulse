-- Event-time guard for state-like subjects (stations, chargers). Kafka orders events per key only, and DLQ replay / offset resets deliberately
-- re-deliver OLD events. Without a guard, a replayed station.offline arriving after a newer station.online would reopen a stale incident.
-- An event is applied only if its occurredAt is not older than the newest event already applied for the same subject.
CREATE TABLE subject_state (
    subject_key   text PRIMARY KEY,          -- 'STATION:<id>' or 'CHARGER:<id>'
    last_event_at timestamptz NOT NULL
);
