-- Metering Service schema (docs/architecture/04-data-architecture.md 2.6 and 2.8). Owned exclusively by this service.
-- Energy semantics (CONTRACT): cumulative_energy_kwh is CUMULATIVE since session start and monotonic non-decreasing per session.
-- Delivered energy is therefore MAX(cumulative), never SUM(rows): a duplicated or redelivered reading can not inflate it.
CREATE TABLE meter_readings (
    session_id            uuid          NOT NULL,
    seq                   bigint        NOT NULL CHECK (seq >= 0),
    charger_id            uuid          NOT NULL,
    measured_at           timestamptz   NOT NULL,
    power_kw              numeric(10,3) NOT NULL CHECK (power_kw >= 0),
    cumulative_energy_kwh numeric(12,4) NOT NULL CHECK (cumulative_energy_kwh >= 0),
    soc_percent           numeric(5,2)  NOT NULL CHECK (soc_percent BETWEEN 0 AND 100),
    -- measured_at must be part of the key of a range-partitioned table; a retransmission carries the identical measured_at.
    PRIMARY KEY (session_id, seq, measured_at)
) PARTITION BY RANGE (measured_at);
-- Daily partitions (meter_readings_YYYYMMDD) are created by PartitionManager before they are needed. There is deliberately
-- no DEFAULT partition: a default partition would make creating the real partition for that day fail once it holds rows.
CREATE INDEX meter_readings_time_idx ON meter_readings (session_id, measured_at);

CREATE TABLE session_meter_state (
    session_id               uuid PRIMARY KEY,
    charger_id               uuid          NOT NULL,
    feeder_id                uuid          NOT NULL,
    status                   text          NOT NULL CHECK (status IN ('ACTIVE', 'PAUSED', 'FINALIZED')),
    energy_requested_kwh     numeric(12,4) NOT NULL,
    delivered_energy_kwh     numeric(12,4) NOT NULL DEFAULT 0,
    latest_power_kw          numeric(10,3) NOT NULL DEFAULT 0,
    latest_soc               numeric(5,2)  NOT NULL DEFAULT 0,
    last_seq                 bigint        NOT NULL DEFAULT -1,
    last_measured_at         timestamptz   NULL,
    last_progress_emitted_at timestamptz   NULL,
    target_notified          boolean       NOT NULL DEFAULT false,
    updated_at               timestamptz   NOT NULL
);
CREATE INDEX session_meter_state_feeder_idx ON session_meter_state (feeder_id, status);

CREATE TABLE outbox_events (
    id           bigserial PRIMARY KEY,
    event_id     uuid        NOT NULL UNIQUE,
    topic        text        NOT NULL,
    event_key    text        NOT NULL,
    event_type   text        NOT NULL,
    payload      jsonb       NOT NULL,
    headers      jsonb       NOT NULL DEFAULT '{}'::jsonb,
    created_at   timestamptz NOT NULL,
    published_at timestamptz NULL
);
CREATE INDEX outbox_unpublished_idx ON outbox_events (id) WHERE published_at IS NULL;

CREATE TABLE processed_events (
    consumer     text        NOT NULL,
    event_id     uuid        NOT NULL,
    processed_at timestamptz NOT NULL,
    PRIMARY KEY (consumer, event_id)
);
