-- Charging Session Service - Initial Schema
-- Owner: gp_session on session_db
-- Doc: docs/architecture/04-data-architecture.md §2.2

CREATE TABLE charging_sessions (
    session_id            UUID          PRIMARY KEY,
    vehicle_id            UUID          NOT NULL,
    station_id            UUID          NULL,
    charger_id            UUID          NULL,
    feeder_id             UUID          NULL,
    reservation_id        UUID          NULL,
    status                TEXT          NOT NULL
        CHECK (status IN ('REQUESTED','WAITING','RESERVED','CHARGING','PAUSED','COMPLETED','FAILED','CANCELLED')),
    status_reason         TEXT          NULL,
    initial_soc_percent   NUMERIC(5,2)  NOT NULL,
    target_soc_percent    NUMERIC(5,2)  NOT NULL,
    current_soc_percent   NUMERIC(5,2)  NOT NULL DEFAULT 0,
    energy_requested_kwh  NUMERIC(10,3) NULL,
    delivered_energy_kwh  NUMERIC(10,3) NOT NULL DEFAULT 0,
    allocated_power_kw    NUMERIC(10,3) NULL,
    departure_at          TIMESTAMPTZ   NOT NULL,
    attempt               INT           NOT NULL DEFAULT 1,
    paused_at             TIMESTAMPTZ   NULL,
    version               BIGINT        NOT NULL DEFAULT 0,
    created_at            TIMESTAMPTZ   NOT NULL DEFAULT now(),
    updated_at            TIMESTAMPTZ   NOT NULL DEFAULT now(),
    started_at            TIMESTAMPTZ   NULL,
    ended_at              TIMESTAMPTZ   NULL,

    -- INV-6: at most one non-terminal session per vehicle
    CONSTRAINT valid_soc CHECK (target_soc_percent > initial_soc_percent)
);

-- INV-6 partial unique index
CREATE UNIQUE INDEX one_open_session_per_vehicle
    ON charging_sessions(vehicle_id)
    WHERE status NOT IN ('COMPLETED','FAILED','CANCELLED');

-- Scheduler query indexes
CREATE INDEX sessions_status_updated_idx  ON charging_sessions(status, updated_at);
CREATE INDEX sessions_departure_active_idx ON charging_sessions(departure_at)
    WHERE status NOT IN ('COMPLETED','FAILED','CANCELLED');
CREATE INDEX sessions_vehicle_idx ON charging_sessions(vehicle_id);

-- ============================================================
-- Session transitions: append-only audit log
-- ============================================================
CREATE TABLE session_transitions (
    id           BIGSERIAL    PRIMARY KEY,
    session_id   UUID         NOT NULL,
    from_status  TEXT         NULL,
    to_status    TEXT         NOT NULL,
    trigger      TEXT         NOT NULL,
    reason       TEXT         NULL,
    causation_id UUID         NULL,
    at           TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE INDEX session_transitions_session_idx ON session_transitions(session_id, at);

-- ============================================================
-- Outbox events
-- ============================================================
CREATE TABLE outbox_events (
    id           BIGSERIAL    PRIMARY KEY,
    event_id     UUID         NOT NULL UNIQUE,
    topic        TEXT         NOT NULL,
    event_key    TEXT         NOT NULL,
    event_type   TEXT         NOT NULL,
    payload      JSONB        NOT NULL,
    headers      JSONB        NOT NULL DEFAULT '{}',
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    published_at TIMESTAMPTZ  NULL
);

CREATE INDEX outbox_unpublished_idx ON outbox_events(id) WHERE published_at IS NULL;

-- ============================================================
-- Processed events (idempotent consumer deduplication)
-- ============================================================
CREATE TABLE processed_events (
    consumer     TEXT        NOT NULL,
    event_id     UUID        NOT NULL,
    processed_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (consumer, event_id)
);

CREATE INDEX processed_events_cleanup_idx ON processed_events(processed_at);

-- ============================================================
-- Idempotency keys (POST /sessions)
-- ============================================================
CREATE TABLE idempotency_keys (
    idem_key        UUID        PRIMARY KEY,
    endpoint        TEXT        NOT NULL,
    request_hash    TEXT        NOT NULL,
    response_status INT         NOT NULL,
    response_body   JSONB       NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idempotency_keys_cleanup_idx ON idempotency_keys(created_at);
