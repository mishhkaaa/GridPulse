-- Allocation Service - Initial Schema
-- Owner: gp_allocation on allocation_db
-- Doc: docs/architecture/04-data-architecture.md §2.3

-- ============================================================
-- Allocation requests: one per session, state machine
-- ============================================================
CREATE TABLE allocation_requests (
    session_id      UUID        PRIMARY KEY,
    vehicle_id      UUID        NOT NULL,
    station_id      UUID        NULL,
    initial_soc     NUMERIC(5,2) NOT NULL,
    target_soc      NUMERIC(5,2) NOT NULL,
    departure_at    TIMESTAMPTZ NOT NULL,
    attempt         INT         NOT NULL DEFAULT 1,
    try_no          INT         NOT NULL DEFAULT 1,  -- within-attempt try counter for deterministic id derivation
    state           TEXT        NOT NULL CHECK (state IN ('PENDING','WAITING','ALLOCATED','DONE','ABORTED')),
    last_rejection  TEXT        NULL,
    priority_score  NUMERIC(10,3) NULL,
    waiting_since   TIMESTAMPTZ NULL,
    version         BIGINT      NOT NULL DEFAULT 0,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX allocation_requests_state_idx ON allocation_requests(state, waiting_since);
CREATE INDEX allocation_requests_departure_idx ON allocation_requests(departure_at) WHERE state IN ('PENDING','WAITING');

-- ============================================================
-- Allocation decisions: one per (session, attempt)
-- ============================================================
CREATE TABLE allocation_decisions (
    allocation_id       UUID        PRIMARY KEY,
    session_id          UUID        NOT NULL,
    attempt             INT         NOT NULL,
    outcome             TEXT        NOT NULL CHECK (outcome IN ('CREATED','REJECTED_RETRYABLE','REJECTED_FINAL','ABORTED')),
    rejection_reason    TEXT        NULL,
    charger_id          UUID        NULL,
    feeder_id           UUID        NULL,
    reservation_id      UUID        NULL,
    proposed_kw         NUMERIC(10,3) NULL,
    granted_kw          NUMERIC(10,3) NULL,
    energy_requested_kwh NUMERIC(10,3) NULL,
    algorithm_version   TEXT        NOT NULL DEFAULT 'deadline-weighted-1',
    decided_at          TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT allocation_decisions_unique_session_attempt UNIQUE (session_id, attempt)
);

CREATE INDEX allocation_decisions_session_idx ON allocation_decisions(session_id);
CREATE INDEX allocation_decisions_outcome_idx ON allocation_decisions(outcome);

-- ============================================================
-- Allocation policy: single-row config
-- ============================================================
CREATE TABLE allocation_policy (
    id                   INT         PRIMARY KEY DEFAULT 1 CHECK (id = 1),
    algorithm            TEXT        NOT NULL DEFAULT 'DEADLINE_WEIGHTED',
    urgency_weight       NUMERIC(5,3) NOT NULL DEFAULT 0.4,
    priority_class_weight NUMERIC(5,3) NOT NULL DEFAULT 0.4,
    wait_time_weight     NUMERIC(5,3) NOT NULL DEFAULT 0.2,
    min_charge_power_kw  NUMERIC(10,3) NOT NULL DEFAULT 1.4,
    reservation_ttl_sec  INT         NOT NULL DEFAULT 30,
    max_attempts         INT         NOT NULL DEFAULT 5,
    retry_tick_sec       INT         NOT NULL DEFAULT 10,
    version              BIGINT      NOT NULL DEFAULT 0,
    updated_at           TIMESTAMPTZ NOT NULL DEFAULT now()
);

INSERT INTO allocation_policy DEFAULT VALUES;

-- ============================================================
-- Vehicle profiles: read model from vehicle.* events
-- ============================================================
CREATE TABLE vehicle_profiles (
    vehicle_id          UUID        PRIMARY KEY,
    battery_capacity_kwh NUMERIC(10,3) NOT NULL,
    max_charge_power_kw NUMERIC(10,3) NOT NULL,
    connector_type      TEXT        NOT NULL,
    priority_class      TEXT        NOT NULL,
    version             BIGINT      NOT NULL DEFAULT 0,
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- ============================================================
-- Charger profiles: read model from station.* / charger.* events
-- ============================================================
CREATE TABLE charger_profiles (
    charger_id    UUID        PRIMARY KEY,
    station_id    UUID        NOT NULL,
    feeder_id     UUID        NOT NULL,
    max_power_kw  NUMERIC(10,3) NOT NULL,
    connector_type TEXT       NOT NULL,
    status        TEXT        NOT NULL DEFAULT 'AVAILABLE',  -- AVAILABLE, OCCUPIED, FAULTED, OFFLINE
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX charger_profiles_station_idx ON charger_profiles(station_id);
CREATE INDEX charger_profiles_feeder_idx ON charger_profiles(feeder_id);
CREATE INDEX charger_profiles_status_idx ON charger_profiles(status);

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
-- Processed events
-- ============================================================
CREATE TABLE processed_events (
    consumer     TEXT        NOT NULL,
    event_id     UUID        NOT NULL,
    processed_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (consumer, event_id)
);

CREATE INDEX processed_events_cleanup_idx ON processed_events(processed_at);
