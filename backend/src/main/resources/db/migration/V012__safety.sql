-- Phase 16: safety on the server (docs/adr/0045).
--
-- The safety domain is not redesigned here. `SafetySession` and `SafetyAlert` keep the shapes ADR
-- 0019 gave them; these tables are the server's copy of them, so that an alert raised on one phone
-- reaches the audience's phones, and an acknowledgement made on one of those reaches the subject.
-- Before this, `SafetySyncGateway` had no implementation and every audience delivery honestly read
-- `AwaitingRemoteCapability`.
--
-- **There is no coordinate in this migration, and there must never be one.** ADR 0019 settled it:
-- a safety record is "identifiers, times and states only - no message, no position". An alert says
-- that somebody needs attention, not where they are. Where they are remains the location cloud's
-- question under its own grant (V005), and a breach of these tables cannot answer it. The one piece
-- of free text is the subject's own note on a session, which they wrote and chose to share.
--
-- What is deliberately absent besides coordinates: no escalation state, no emergency-services
-- field, no automatic anything. Phase 16 synchronises the workflows that exist and invents none.

-- A person asked to be checked on, and by when. The audience is a circle; who within it may see it
-- is decided by the evaluator on the circle standing, not stored here as a list.
CREATE TABLE safety_sessions (
    id                  uuid PRIMARY KEY,
    subject_id          uuid        NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    circle_id           uuid        NOT NULL REFERENCES circles (id) ON DELETE CASCADE,
    kind                text        NOT NULL CHECK (kind IN ('CheckIn', 'Journey')),
    -- A journey's destination in the subject's own words, which is the only thing `Journey` carries
    -- besides being a journey. A *label*, never a coordinate — the same line V006 draws for a trip.
    journey_label       text        CHECK (journey_label IS NULL OR char_length(journey_label) BETWEEN 1 AND 60),
    -- The subject's own words about what they are doing. Theirs, short, and optional.
    note                text        CHECK (note IS NULL OR char_length(note) BETWEEN 1 AND 120),
    created_at          timestamptz NOT NULL,
    -- When they expect to be done. The deadline a missed check-in is measured against, and the
    -- reason this needs no scheduler: it is compared to the clock on a read (ADR 0024).
    expected_until      timestamptz NOT NULL,
    state               text        NOT NULL CHECK (state IN ('Active', 'Completed', 'Cancelled', 'Missed')),
    ended_at            timestamptz,
    -- When the miss was *observed*, which is not when the deadline passed: a phone that was off does
    -- not make the observation retroactive, and the domain refuses a miss observed before its own
    -- deadline.
    missed_observed_at  timestamptz,
    updated_at          timestamptz NOT NULL,
    CHECK (expected_until > created_at),
    CHECK ((kind = 'Journey') = (journey_label IS NOT NULL)),
    CHECK ((state IN ('Completed', 'Cancelled', 'Missed')) = (ended_at IS NOT NULL)),
    CHECK (ended_at IS NULL OR ended_at >= created_at),
    CHECK ((state = 'Missed') = (missed_observed_at IS NOT NULL)),
    CHECK (missed_observed_at IS NULL OR missed_observed_at >= expected_until)
);
-- The subject's own read, and the audience's: "what is running in this circle right now".
CREATE INDEX safety_sessions_circle_idx ON safety_sessions (circle_id, created_at DESC);
CREATE INDEX safety_sessions_subject_idx ON safety_sessions (subject_id, created_at DESC);
-- The retention sweep's read: sessions that finished long enough ago to drop. Partial, because a
-- running session is never in it and the overwhelming majority of rows have finished.
CREATE INDEX safety_sessions_ended_idx ON safety_sessions (ended_at) WHERE ended_at IS NOT NULL;

-- Something needs the audience's attention: a missed check-in, or a request for help.
CREATE TABLE safety_alerts (
    id                  uuid PRIMARY KEY,
    subject_id          uuid        NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    circle_id           uuid        NOT NULL REFERENCES circles (id) ON DELETE CASCADE,
    cause               text        NOT NULL CHECK (cause IN ('MissedCheckIn', 'HelpRequested')),
    -- The session a missed check-in came from. Part of the cause in the domain
    -- (`MissedCheckIn(sessionId)`), so it is stored rather than invented — and stored exactly when
    -- the cause is that one.
    --
    -- **Deliberately not a foreign key.** An alert outlives the session that raised it: sessions are
    -- dropped by retention long before anybody stops caring that somebody needed attention. A
    -- CASCADE would delete the alert with the session, and SET NULL would leave a `MissedCheckIn`
    -- with no session, which the domain refuses to construct. So this is an id of something that may
    -- no longer exist, which is what it honestly is.
    session_id          uuid,
    created_at          timestamptz NOT NULL,
    state               text        NOT NULL CHECK (state IN ('Open', 'Acknowledged', 'Resolved')),
    resolved_at         timestamptz,
    resolution          text        CHECK (resolution IS NULL OR resolution IN ('ConfirmedOkay', 'Withdrawn')),
    updated_at          timestamptz NOT NULL,
    CHECK ((cause = 'MissedCheckIn') = (session_id IS NOT NULL)),
    CHECK ((state = 'Resolved') = (resolved_at IS NOT NULL)),
    CHECK ((state = 'Resolved') = (resolution IS NOT NULL)),
    CHECK (resolved_at IS NULL OR resolved_at >= created_at)
);
CREATE INDEX safety_alerts_circle_idx ON safety_alerts (circle_id, created_at DESC);
CREATE INDEX safety_alerts_subject_idx ON safety_alerts (subject_id, created_at DESC);
-- The audience's read that matters most: what is still open in this circle.
CREATE INDEX safety_alerts_open_idx ON safety_alerts (circle_id, created_at DESC) WHERE state <> 'Resolved';
CREATE INDEX safety_alerts_resolved_idx ON safety_alerts (resolved_at) WHERE resolved_at IS NOT NULL;

-- "I have seen this." One per person per alert, which is the domain's own rule: a repeated
-- acknowledgement by the same person changes nothing.
--
-- The subject cannot appear here. The domain refuses it - `acknowledgements.none { it.by == subject }`
-- - and so does the service, because "I acknowledge my own alarm" is not a fact about anybody being
-- looked after.
CREATE TABLE safety_acknowledgements (
    alert_id        uuid        NOT NULL REFERENCES safety_alerts (id) ON DELETE CASCADE,
    account_id      uuid        NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    acknowledged_at timestamptz NOT NULL,
    PRIMARY KEY (alert_id, account_id)
);

-- What Cirava can truthfully say about one audience member receiving one alert.
--
-- A row appears when the server has actually done something, and says which: `Sent` once it has
-- accepted the alert for that person, `Delivered` only if their device says it arrived,
-- `Acknowledged` once somebody read it and said so - the strongest proof there is - and `Failed`
-- when an attempt failed for a reason worth keeping. `AwaitingRemoteCapability` is the
-- *absence* of a row, which is why it is not in the CHECK: it means nothing has been attempted yet,
-- and an absent row says that better than a stored word would.
CREATE TABLE safety_deliveries (
    alert_id        uuid        NOT NULL REFERENCES safety_alerts (id) ON DELETE CASCADE,
    account_id      uuid        NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    status          text        NOT NULL CHECK (status IN ('Sent', 'Delivered', 'Failed', 'Acknowledged')),
    updated_at      timestamptz NOT NULL,
    PRIMARY KEY (alert_id, account_id)
);
