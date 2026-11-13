-- Station Service schema (docs/architecture/04-data-architecture.md 2.4 and 2.8). Owned exclusively by this service.
-- feeder_id is a plain uuid: the feeder belongs to Grid Capacity Service, no cross-service FK (eventual integrity via reconciliation).
CREATE TABLE stations (
    station_id     uuid PRIMARY KEY,
    name           text        NOT NULL,
    feeder_id      uuid        NOT NULL,
    status         text        NOT NULL CHECK (status IN ('ONLINE', 'OFFLINE')),
    offline_reason text        NULL CHECK (offline_reason IN ('HEARTBEAT_TIMEOUT', 'MANUAL', 'FAULT')),
    version        bigint      NOT NULL DEFAULT 0,
    created_at     timestamptz NOT NULL,
    updated_at     timestamptz NOT NULL
);
CREATE INDEX stations_feeder_idx ON stations (feeder_id);
CREATE INDEX stations_created_idx ON stations (created_at, station_id);

CREATE TABLE chargers (
    charger_id     uuid PRIMARY KEY,
    station_id     uuid          NOT NULL REFERENCES stations (station_id),
    max_power_kw   numeric(10,3) NOT NULL CHECK (max_power_kw > 0 AND max_power_kw <= 350),
    connector_type text          NOT NULL CHECK (connector_type IN ('CCS2', 'TYPE2', 'CHADEMO')),
    faulted        boolean       NOT NULL DEFAULT false,
    fault_reason   text          NULL CHECK (fault_reason IN ('HARDWARE_FAULT', 'TELEMETRY_SILENT', 'DISCONNECTED')),
    version        bigint        NOT NULL DEFAULT 0
);
CREATE INDEX chargers_station_idx ON chargers (station_id);

CREATE TABLE charger_claims (
    claim_id    uuid PRIMARY KEY,
    charger_id  uuid        NOT NULL REFERENCES chargers (charger_id),
    session_id  uuid        NOT NULL,
    status      text        NOT NULL CHECK (status IN ('HELD', 'CONFIRMED', 'RELEASED')),
    expires_at  timestamptz NULL,
    created_at  timestamptz NOT NULL,
    released_at timestamptz NULL
);
-- INV-3: at most one active claim per charger and per session. The database, not application code, guarantees it.
CREATE UNIQUE INDEX one_active_claim_per_charger ON charger_claims (charger_id) WHERE status IN ('HELD', 'CONFIRMED');
CREATE UNIQUE INDEX one_active_claim_per_session ON charger_claims (session_id) WHERE status IN ('HELD', 'CONFIRMED');
CREATE INDEX claims_expiry_idx ON charger_claims (expires_at) WHERE status = 'HELD';
CREATE INDEX claims_session_idx ON charger_claims (session_id);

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

CREATE TABLE idempotency_keys (
    idem_key        uuid PRIMARY KEY,
    endpoint        text        NOT NULL,
    request_hash    text        NOT NULL,
    response_status int         NULL,
    response_body   jsonb       NULL,
    created_at      timestamptz NOT NULL
);
