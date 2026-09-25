-- Phase 14: shared trips (docs/adr/0043). Two objects: what a viewer is shown, and the
-- consent that lets them see it.
--
-- What is deliberately absent, and must stay absent: coordinates, polylines, waypoints,
-- any route geometry, and any per-point trail. A trip on the server is a destination
-- *label*, a state, and an ETA — the answers a viewer actually needs ("on the way to the
-- clinic, about 12 minutes"). The traveller's position, if they share it at all, comes
-- from the location cloud under its own separate grant (V005); a trip grant is not a
-- location grant and nothing here reads one. Route geometry stays on the device that
-- planned it, so a breach of this table cannot reconstruct anybody's journey.

-- The server's narrow view of a trip. Narrower than the app's `Trip` on purpose: the app's
-- holds the destination coordinate and the encoded route, and neither is sent.
CREATE TABLE trips (
    id                  uuid PRIMARY KEY,
    account_id          uuid        NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    state               text        NOT NULL CHECK (state IN ('Planned', 'Started', 'Active', 'Arriving', 'Completed', 'Cancelled', 'Abandoned', 'Failed')),
    travel_mode         text        NOT NULL CHECK (travel_mode IN ('Drive', 'Walk', 'Cycle')),
    -- The traveller's own words for where they are going. Never a coordinate, never a place id.
    destination_label   text        NOT NULL CHECK (char_length(destination_label) BETWEEN 1 AND 200),
    started_at          timestamptz NOT NULL,
    updated_at          timestamptz NOT NULL,
    ended_at            timestamptz,
    -- The ETA as computed on the device, with the honesty of its source carried along so a
    -- viewer is never shown a derived guess as if a live route had produced it.
    eta_at              timestamptz,
    eta_source          text        CHECK (eta_source IS NULL OR eta_source IN ('PlannedDuration', 'LiveRoute', 'Derived')),
    eta_computed_at     timestamptz,
    remaining_seconds   integer     CHECK (remaining_seconds IS NULL OR (remaining_seconds >= 0 AND remaining_seconds <= 86400)),
    remaining_meters    integer     CHECK (remaining_meters IS NULL OR (remaining_meters >= 0 AND remaining_meters <= 20000000)),
    progress_fraction   real        CHECK (progress_fraction IS NULL OR (progress_fraction >= 0 AND progress_fraction <= 1)),
    CHECK ((state IN ('Completed', 'Cancelled', 'Abandoned', 'Failed')) = (ended_at IS NOT NULL)),
    CHECK (ended_at IS NULL OR ended_at >= started_at),
    -- An ETA is a time and a source together, or neither; half of one is not presentable.
    CHECK ((eta_at IS NULL) = (eta_source IS NULL)),
    CHECK ((eta_at IS NULL) = (eta_computed_at IS NULL))
);
CREATE INDEX trips_account_idx ON trips (account_id, started_at DESC);
-- The retention worker's read: finished trips old enough to drop. A trip is not history
-- (docs/adr/0043); nothing here is kept as a record of where someone has been.
CREATE INDEX trips_ended_idx ON trips (ended_at) WHERE ended_at IS NOT NULL;

-- "The active members of this circle may see this trip." The server copy of TripShareGrant:
-- one traveller, one circle, one trip, role-blind, revocable, optionally expiring. The
-- evaluator reads it on every ViewTrip decision and no role stands in for it.
CREATE TABLE trip_shares (
    id              uuid PRIMARY KEY,
    trip_id         uuid        NOT NULL REFERENCES trips (id) ON DELETE CASCADE,
    circle_id       uuid        NOT NULL REFERENCES circles (id) ON DELETE CASCADE,
    granter         uuid        NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    created_at      timestamptz NOT NULL,
    expires_at      timestamptz,
    state           text        NOT NULL CHECK (state IN ('Granted', 'Expired', 'Revoked')),
    revoked_at      timestamptz,
    CHECK (expires_at IS NULL OR expires_at > created_at),
    CHECK ((state = 'Revoked') = (revoked_at IS NOT NULL))
);
-- At most one live share per trip per circle; ended ones stay for the traveller's own audit
-- until the trip itself is dropped.
CREATE UNIQUE INDEX trip_shares_live_idx ON trip_shares (trip_id, circle_id) WHERE state = 'Granted';
-- The viewer's read: which trips does this circle currently show me?
CREATE INDEX trip_shares_circle_idx ON trip_shares (circle_id, granter) WHERE state = 'Granted';
