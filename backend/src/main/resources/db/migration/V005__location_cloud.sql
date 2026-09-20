-- Phase 12: the location cloud (docs/adr/0038). Four concerns, four objects, never one table:
-- consent (grants), the current point (latest), a bounded trail (history), and who saw what (audit).

-- Explicit consent from one person to one other person inside one circle: the server copy of
-- LocationShareGrant. The evaluator reads it on every ViewLocation decision; no role stands in.
CREATE TABLE location_grants (
    id              uuid PRIMARY KEY,
    circle_id       uuid        NOT NULL REFERENCES circles (id) ON DELETE CASCADE,
    granter         uuid        NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    recipient       uuid        NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    scope           text        NOT NULL CHECK (scope IN ('Continuous')),
    created_at      timestamptz NOT NULL,
    expires_at      timestamptz,
    state           text        NOT NULL CHECK (state IN ('Granted', 'Expired', 'Revoked')),
    revoked_at      timestamptz,
    CHECK (granter <> recipient),
    CHECK (expires_at IS NULL OR expires_at > created_at),
    CHECK ((state = 'Revoked') = (revoked_at IS NOT NULL))
);
-- At most one live grant per pair per circle; ended ones stay for the person's own audit.
CREATE UNIQUE INDEX location_grants_live_idx ON location_grants (circle_id, granter, recipient) WHERE state = 'Granted';
CREATE INDEX location_grants_recipient_idx ON location_grants (recipient) WHERE state = 'Granted';
CREATE INDEX location_grants_granter_idx ON location_grants (granter) WHERE state = 'Granted';

-- One row per account: the point a viewer is shown. Upserted, never appended. `captured_at` is the
-- device's clock, `received_at` the server's; a publication only replaces the row when its capture is
-- newer (the monotonic rule), so two devices cannot flap and a late packet cannot move a person back.
CREATE TABLE latest_locations (
    account_id      uuid        PRIMARY KEY REFERENCES accounts (id) ON DELETE CASCADE,
    device_id       text        NOT NULL CHECK (char_length(device_id) BETWEEN 1 AND 128),
    device_seq      bigint      NOT NULL CHECK (device_seq >= 0),
    captured_at     timestamptz NOT NULL,
    received_at     timestamptz NOT NULL,
    point           geography(Point, 4326) NOT NULL,
    accuracy_m      real        CHECK (accuracy_m IS NULL OR (accuracy_m > 0 AND accuracy_m <= 10000)),
    precision       text        NOT NULL CHECK (precision IN ('Precise', 'Approximate')),
    source          text        NOT NULL CHECK (source IN ('Gnss', 'Network', 'Passive', 'Unknown')),
    mocked          boolean     NOT NULL,
    speed_mps       real        CHECK (speed_mps IS NULL OR (speed_mps >= 0 AND speed_mps <= 150)),
    bearing_deg     real        CHECK (bearing_deg IS NULL OR (bearing_deg >= 0 AND bearing_deg < 360)),
    updated_at      timestamptz NOT NULL
);
-- No spatial index yet: every Phase 12 read is by a set of account ids (the circle's visible members).
-- The GiST index arrives with the first query that needs geometry, with its plan recorded (docs/adr/0038).

-- The bounded trail. Separate from the latest point so the hot upsert never grows a table, and so
-- retention, deletion and export can treat the trail as its own dataset. The retention worker keeps
-- it inside the configured days and per-day point cap; the phone never reads it in Phase 12.
CREATE TABLE location_history (
    id              bigserial   PRIMARY KEY,
    account_id      uuid        NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    device_id       text        NOT NULL,
    device_seq      bigint      NOT NULL,
    captured_at     timestamptz NOT NULL,
    received_at     timestamptz NOT NULL,
    point           geography(Point, 4326) NOT NULL,
    accuracy_m      real,
    precision       text        NOT NULL CHECK (precision IN ('Precise', 'Approximate')),
    source          text        NOT NULL,
    mocked          boolean     NOT NULL,
    UNIQUE (account_id, device_id, device_seq)
);
CREATE INDEX location_history_account_time_idx ON location_history (account_id, captured_at DESC);

-- Per-device publication cursor: the highest sequence accepted, so a retried batch is recognised and
-- never becomes a duplicate trail point.
CREATE TABLE location_publications (
    account_id      uuid        NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    device_id       text        NOT NULL,
    last_seq        bigint      NOT NULL CHECK (last_seq >= 0),
    updated_at      timestamptz NOT NULL,
    PRIMARY KEY (account_id, device_id)
);

-- Who did what about whose location: actor, subject, scope, action, time. Never a coordinate.
CREATE TABLE location_audit (
    id              uuid PRIMARY KEY,
    seq             bigserial   NOT NULL,
    actor           uuid        REFERENCES accounts (id) ON DELETE SET NULL,
    subject         uuid        NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    circle_id       uuid,
    action          text        NOT NULL CHECK (action IN ('ShareGranted', 'ShareRevoked', 'ShareExpired', 'PublishingStarted', 'PublishingStopped', 'ViewDenied', 'SubscriptionDenied', 'HistoryDeleted')),
    at              timestamptz NOT NULL,
    device_id       text
);
CREATE INDEX location_audit_subject_idx ON location_audit (subject, at DESC, seq DESC);
