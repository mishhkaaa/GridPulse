-- Reference DDL for the per-service technical tables (docs/architecture/04-data-architecture.md section 2.8).
-- Each service copies this into its OWN Flyway migration; the library never creates tables.
CREATE TABLE outbox_events (
    id           bigserial PRIMARY KEY,
    event_id     uuid        NOT NULL UNIQUE,
    topic        text        NOT NULL,
    event_key    text        NOT NULL,
    event_type   text        NOT NULL,
    payload      jsonb       NOT NULL,   -- the complete event envelope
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

CREATE TABLE test_business (
    id    uuid PRIMARY KEY,
    value text NOT NULL
);
