-- Phase 17 (docs/adr/0046): the activity a phone derived for itself, and driving summaries.
--
-- Two things, one migration, because they are the same subject at two timescales: what somebody is
-- doing now, and what they did. Neither holds a coordinate. Where somebody is stays the location
-- cloud's question under its own grant, and a driving summary that carried positions would be a
-- route log wearing a different name (ADR 0025, and V012 held the same line for safety).

-- ---------------------------------------------------------------------------------------------
-- Current activity, on the row that already holds the current position.
--
-- Here rather than in a table of its own because it has exactly the lifetime, the authority and the
-- audience of the latest point: it is derived from that point's own sample stream on the publisher's
-- device, it is replaced by the next upload, and it is visible to whoever the location grant already
-- lets see the position. A separate table would need its own retention, its own read path and its own
-- authorization, all of which would have to agree with these forever.
--
-- Nullable because an older client does not send it, and because "no activity" is a real answer: a
-- phone that cannot classify must not be made to look stationary.
ALTER TABLE latest_locations
    ADD COLUMN activity           text,
    ADD COLUMN activity_certainty text,
    ADD COLUMN activity_at        timestamptz;

-- The vocabulary is closed on purpose. A CHECK rather than a lookup table because these five values
-- are a product decision, not data: adding one is a code change that has to reach the app, the facts
-- and the copy, and it should not be possible to do it with an INSERT.
ALTER TABLE latest_locations
    ADD CONSTRAINT latest_locations_activity_check
        CHECK (activity IS NULL OR activity IN ('Stationary', 'Walking', 'Cycling', 'Driving', 'Unknown')),
    ADD CONSTRAINT latest_locations_activity_certainty_check
        CHECK (activity_certainty IS NULL OR activity_certainty IN ('Low', 'Medium', 'High')),
    -- The three travel together or not at all: a kind with no certainty would be read as confident,
    -- and a certainty with no kind means nothing.
    ADD CONSTRAINT latest_locations_activity_complete_check
        CHECK (num_nulls(activity, activity_certainty, activity_at) IN (0, 3)),
    -- Cycling cannot be High (docs/adr/0046): the band overlaps a fast walk from below and congested
    -- traffic from above. The domain refuses to construct it; the database refuses to store it, so a
    -- future writer that bypasses the domain cannot smuggle it in.
    ADD CONSTRAINT latest_locations_cycling_not_high_check
        CHECK (activity IS DISTINCT FROM 'Cycling' OR activity_certainty IS DISTINCT FROM 'High');

-- ---------------------------------------------------------------------------------------------
-- Driving summaries: what a drive was, never where it went.
--
-- One row per ended drive. The device keeps its own copy for seven days (DrivingRetentionPolicy);
-- this is the server's, so a summary survives a reinstall and can be read by somebody the driver
-- shared with. Authorization is Action.ViewDriving on the existing DrivingShareGrant — the grant
-- chain's second link — which is the right gate precisely because history reveals routine where a
-- single position does not (docs/adr/0046 decision 29).
CREATE TABLE driving_summaries (
    -- The device's own id for the drive, so a retried upload is the same summary rather than a second
    -- one. The same trick V011 used for messages: idempotency as a constraint, not a convention.
    id               uuid        PRIMARY KEY,
    account_id       uuid        NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    started_at       timestamptz NOT NULL,
    ended_at         timestamptz NOT NULL,
    -- Stored rather than derived because the device knows how much of the drive it actually observed;
    -- ended_at - started_at would count the minutes it was asleep.
    duration_seconds integer     NOT NULL CHECK (duration_seconds >= 0),
    -- Null when the phone could not measure it honestly. A zero would read as "went nowhere".
    distance_meters  integer     CHECK (distance_meters IS NULL OR distance_meters >= 0),
    certainty        text        NOT NULL CHECK (certainty IN ('Low', 'Medium', 'High')),
    -- The trip this drive belonged to, when the driver declared one. ON DELETE SET NULL, not CASCADE:
    -- deleting a trip must not delete the fact that somebody drove, which is the mistake V011 made
    -- with conversations.created_by and V013 had to undo.
    trip_id          uuid        REFERENCES trips (id) ON DELETE SET NULL,
    created_at       timestamptz NOT NULL,
    CONSTRAINT driving_summaries_order_check CHECK (ended_at >= started_at)
);

-- The two access paths, and only those: a person's own history newest-first, and the retention sweep.
CREATE INDEX driving_summaries_account_idx ON driving_summaries (account_id, started_at DESC);
CREATE INDEX driving_summaries_retention_idx ON driving_summaries (ended_at);
CREATE INDEX driving_summaries_trip_idx ON driving_summaries (trip_id) WHERE trip_id IS NOT NULL;
