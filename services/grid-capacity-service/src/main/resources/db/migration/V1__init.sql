-- Grid Capacity Service - Initial Schema
-- Owner: gp_grid on grid_db
-- Doc: docs/architecture/04-data-architecture.md §2.1

-- ============================================================
-- Feeders: feeder transformer capacity pools
-- ============================================================
CREATE TABLE feeders (
    feeder_id    UUID         PRIMARY KEY,
    name         TEXT         NOT NULL,
    capacity_kw  NUMERIC(10,3) NOT NULL CHECK (capacity_kw >= 0),
    reserved_kw  NUMERIC(10,3) NOT NULL DEFAULT 0,  -- maintained counter: sum of HELD+CONFIRMED granted_kw
    version      BIGINT       NOT NULL DEFAULT 0,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),

    -- INV-1: committed power never exceeds capacity (defence in depth)
    CONSTRAINT feeder_never_overcommitted CHECK (reserved_kw >= 0 AND reserved_kw <= capacity_kw)
);

CREATE UNIQUE INDEX feeders_name_unique ON feeders(name);

-- ============================================================
-- Reservations: capacity reservations (HELD -> CONFIRMED -> RELEASED)
-- ============================================================
CREATE TABLE reservations (
    reservation_id UUID         PRIMARY KEY,
    request_id     UUID         NOT NULL UNIQUE,  -- idempotency: one reservation per request
    session_id     UUID         NOT NULL,
    feeder_id      UUID         NOT NULL REFERENCES feeders(feeder_id),
    granted_kw     NUMERIC(10,3) NOT NULL CHECK (granted_kw > 0),
    min_kw         NUMERIC(10,3) NOT NULL,
    priority       INT          NOT NULL,
    status         TEXT         NOT NULL CHECK (status IN ('HELD','CONFIRMED','RELEASED')),
    release_reason TEXT         NULL,
    expires_at     TIMESTAMPTZ  NOT NULL,
    confirmed_at   TIMESTAMPTZ  NULL,
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),
    released_at    TIMESTAMPTZ  NULL,

    -- INV-2: at most one active (HELD/CONFIRMED) reservation per session
    CONSTRAINT reservation_min_kw_check CHECK (
        (status IN ('HELD','CONFIRMED') AND min_kw > 0 AND min_kw <= granted_kw)
        OR status = 'RELEASED'
    )
);

-- INV-2 enforcement: partial unique index
CREATE UNIQUE INDEX one_active_reservation_per_session
    ON reservations(session_id)
    WHERE status IN ('HELD', 'CONFIRMED');

-- For filtering by feeder+status (reservation protocol queries)
CREATE INDEX reservations_feeder_status_idx ON reservations(feeder_id, status);

-- For expiry sweeper
CREATE INDEX reservations_expires_held_idx ON reservations(expires_at) WHERE status = 'HELD';

-- For listing by session
CREATE INDEX reservations_session_id_idx ON reservations(session_id);

-- ============================================================
-- Capacity changes: append-only audit log
-- ============================================================
CREATE TABLE capacity_changes (
    change_id           UUID        PRIMARY KEY,
    feeder_id           UUID        NOT NULL REFERENCES feeders(feeder_id),
    previous_kw         NUMERIC(10,3) NOT NULL,
    new_kw              NUMERIC(10,3) NOT NULL,
    reason              TEXT        NOT NULL,
    committed_after_kw  NUMERIC(10,3) NOT NULL,  -- reserved_kw after the change
    curtailed           BOOLEAN     NOT NULL DEFAULT false,
    at                  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX capacity_changes_feeder_idx ON capacity_changes(feeder_id, at);

-- ============================================================
-- Outbox events (transactional outbox pattern)
-- Doc: docs/architecture/05-consistency-and-transactions.md §6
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
-- Doc: docs/architecture/05-consistency-and-transactions.md §5
-- ============================================================
CREATE TABLE processed_events (
    consumer     TEXT        NOT NULL,
    event_id     UUID        NOT NULL,
    processed_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (consumer, event_id)
);

CREATE INDEX processed_events_cleanup_idx ON processed_events(processed_at);

-- ============================================================
-- Idempotency keys (for client-facing POST endpoints)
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
