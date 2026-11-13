-- Incident & Recovery Service schema (docs/architecture/04-data-architecture.md 2.7 and 2.8). Owned exclusively by this service.
CREATE TABLE incidents (
    incident_id         uuid PRIMARY KEY,
    type                text        NOT NULL CHECK (type IN ('STATION_OUTAGE','CHARGER_FAULT','CAPACITY_REDUCTION','TELEMETRY_SILENT','SESSION_STUCK','CONSUMER_DLQ','RESERVATION_ORPHAN')),
    severity            text        NOT NULL CHECK (severity IN ('LOW','MEDIUM','HIGH','CRITICAL')),
    status              text        NOT NULL CHECK (status IN ('OPEN','MITIGATING','RESOLVED')),
    subject_type        text        NOT NULL CHECK (subject_type IN ('STATION','CHARGER','FEEDER','SESSION','TOPIC')),
    subject_id          text        NOT NULL,
    summary             text        NOT NULL,
    context             jsonb       NOT NULL DEFAULT '{}'::jsonb,
    opened_at           timestamptz NOT NULL,
    mitigating_at       timestamptz NULL,
    resolved_at         timestamptz NULL,
    resolution          text        NULL CHECK (resolution IN ('AUTO_RECOVERED','REPAIRED_BY_RECONCILIATION','MANUAL')),
    time_to_recover_sec numeric(12,3) NULL,
    escalated           boolean     NOT NULL DEFAULT false,
    version             bigint      NOT NULL DEFAULT 0
);
-- Deduplication guarantee: at most ONE unresolved incident per (type, subject), enforced by the database.
CREATE UNIQUE INDEX one_open_incident_per_subject ON incidents (type, subject_id) WHERE status <> 'RESOLVED';
CREATE INDEX incidents_status_idx ON incidents (status, opened_at);
CREATE INDEX incidents_opened_idx ON incidents (opened_at DESC, incident_id);

CREATE TABLE incident_history (
    id          bigserial PRIMARY KEY,
    incident_id uuid        NOT NULL REFERENCES incidents (incident_id),
    at          timestamptz NOT NULL,
    from_status text        NULL,
    to_status   text        NOT NULL,
    note        text        NOT NULL
);
CREATE INDEX incident_history_incident_idx ON incident_history (incident_id, id);

CREATE TABLE reconciliation_runs (
    run_id      uuid PRIMARY KEY,
    status      text        NOT NULL CHECK (status IN ('RUNNING','COMPLETED','FAILED')),
    dry_run     boolean     NOT NULL,
    started_at  timestamptz NOT NULL,
    finished_at timestamptz NULL
);
-- Only one run may be RUNNING at a time (concurrent start -> 409).
CREATE UNIQUE INDEX one_running_reconciliation ON reconciliation_runs ((true)) WHERE status = 'RUNNING';
CREATE TABLE reconciliation_findings (
    id         bigserial PRIMARY KEY,
    run_id     uuid NOT NULL REFERENCES reconciliation_runs (run_id),
    check_code text NOT NULL,
    subject_id text NOT NULL,
    action     text NOT NULL,
    outcome    text NOT NULL CHECK (outcome IN ('REPAIRED','WOULD_REPAIR','FAILED','ESCALATED','OBSERVED'))
);
CREATE INDEX reconciliation_findings_run_idx ON reconciliation_findings (run_id, id);
-- Two-observation rule: an inconsistency is repaired only after it was seen in two consecutive runs (in-flight events are not errors).
CREATE TABLE reconciliation_observations (
    check_code text NOT NULL,
    subject_id text NOT NULL,
    first_run  uuid NOT NULL,
    last_run   uuid NOT NULL,
    PRIMARY KEY (check_code, subject_id)
);

CREATE TABLE dlq_replays (
    replay_id   uuid PRIMARY KEY,
    topic       text        NOT NULL,
    status      text        NOT NULL CHECK (status IN ('RUNNING','COMPLETED','FAILED')),
    requested   int         NOT NULL,
    republished int         NOT NULL DEFAULT 0,
    skipped     int         NOT NULL DEFAULT 0,
    created_at  timestamptz NOT NULL
);
CREATE TABLE replayed_records (
    topic        text   NOT NULL,
    partition_no int    NOT NULL,
    kafka_offset bigint NOT NULL,
    replay_id    uuid   NOT NULL,
    replayed_at  timestamptz NOT NULL,
    PRIMARY KEY (topic, partition_no, kafka_offset)
);

-- Telemetry-gap detector state, one row per session that is (or was) CHARGING.
CREATE TABLE session_liveness (
    session_id       uuid PRIMARY KEY,
    charger_id       uuid        NOT NULL,
    monitored        boolean     NOT NULL,
    last_progress_at timestamptz NOT NULL,
    updated_at       timestamptz NOT NULL
);
CREATE INDEX session_liveness_monitored_idx ON session_liveness (last_progress_at) WHERE monitored;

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
