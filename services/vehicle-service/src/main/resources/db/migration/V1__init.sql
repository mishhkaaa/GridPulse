-- Vehicle Service schema (docs/architecture/04-data-architecture.md 2.5 and 2.8). Owned exclusively by this service.
CREATE TABLE vehicles (
    vehicle_id          uuid PRIMARY KEY,
    registration_number text          NOT NULL,
    battery_capacity_kwh numeric(10,3) NOT NULL CHECK (battery_capacity_kwh > 0 AND battery_capacity_kwh <= 250),
    max_charge_power_kw  numeric(10,3) NOT NULL CHECK (max_charge_power_kw > 0 AND max_charge_power_kw <= 350),
    connector_type      text          NOT NULL CHECK (connector_type IN ('CCS2', 'TYPE2', 'CHADEMO')),
    priority_class      text          NOT NULL CHECK (priority_class IN ('STANDARD', 'PRIORITY', 'EMERGENCY')),
    version             bigint        NOT NULL DEFAULT 0,
    created_at          timestamptz   NOT NULL,
    updated_at          timestamptz   NOT NULL
);
CREATE UNIQUE INDEX vehicles_registration_number_uq ON vehicles (registration_number);
CREATE INDEX vehicles_created_idx ON vehicles (created_at, vehicle_id);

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

CREATE TABLE idempotency_keys (
    idem_key        uuid PRIMARY KEY,
    endpoint        text        NOT NULL,
    request_hash    text        NOT NULL,
    response_status int         NULL,
    response_body   jsonb       NULL,
    created_at      timestamptz NOT NULL
);
