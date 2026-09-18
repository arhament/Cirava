-- Cirava backend baseline (docs/adr/0032, 0035).
-- Every migration is forward-only, checksummed by Flyway and applied by the migration role.

CREATE EXTENSION IF NOT EXISTS postgis;
CREATE EXTENSION IF NOT EXISTS pgcrypto;

-- Transactional outbox: written in the same transaction as the state it describes.
CREATE TABLE outbox_events (
    id              uuid PRIMARY KEY,
    aggregate_type  text        NOT NULL CHECK (char_length(aggregate_type) BETWEEN 1 AND 64),
    aggregate_id    text        NOT NULL CHECK (char_length(aggregate_id) BETWEEN 1 AND 128),
    event_type      text        NOT NULL CHECK (char_length(event_type) BETWEEN 1 AND 64),
    payload         jsonb       NOT NULL,
    created_at      timestamptz NOT NULL,
    available_at    timestamptz NOT NULL,
    attempts        integer     NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    status          text        NOT NULL CHECK (status IN ('pending', 'dispatched', 'failed')),
    last_error      text,
    dispatched_at   timestamptz
);
-- The dispatcher's claim query: pending rows in creation order, cheap to scan.
CREATE INDEX outbox_events_pending_idx ON outbox_events (available_at, created_at) WHERE status = 'pending';
CREATE INDEX outbox_events_aggregate_idx ON outbox_events (aggregate_type, aggregate_id);

-- Idempotency: one outcome per (scope, key); retention by expires_at.
CREATE TABLE idempotency_keys (
    scope           text        NOT NULL CHECK (char_length(scope) BETWEEN 1 AND 256),
    idem_key        text        NOT NULL CHECK (char_length(idem_key) BETWEEN 8 AND 128),
    request_hash    text        NOT NULL CHECK (char_length(request_hash) = 64),
    status_code     integer,
    response_body   text,
    content_type    text,
    created_at      timestamptz NOT NULL,
    expires_at      timestamptz NOT NULL,
    PRIMARY KEY (scope, idem_key)
);
CREATE INDEX idempotency_keys_expires_idx ON idempotency_keys (expires_at);

-- The application role reads the migration ledger and PostGIS's reference catalogue;
-- it never writes either. (The role is created outside migrations, before the first one.)
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'cirava_app') THEN
        REVOKE INSERT, UPDATE, DELETE ON flyway_schema_history, spatial_ref_sys FROM cirava_app;
    END IF;
END
$$;
