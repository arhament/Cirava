-- Phase 15: the family planner (docs/adr/0044). Circle-owned objects: gatherings and who was
-- invited, the consent that shows an attendee on their way, tasks, shopping, birthdays and
-- announcements.
--
-- Two things are deliberately different from the trips of V006, and both are argued in ADR 0044:
--
--   * A gathering stores its venue's **coordinate**, where a trip stores none. A trip's geometry
--     is one person's live movement; a venue is a fixed address the host invited people to, and
--     an attendee cannot be sent somewhere the server refuses to hold. Nothing else geographic is
--     stored: no attendee positions, no routes, no polylines, no arrival traces.
--   * Recurrence is columns on the gathering, not rows per occurrence. Occurrences are computed
--     on read inside a bounded window, so a weekly dinner is one row forever.

-- One gathering. The attendee set is deliberately a separate table: drawing a calendar must not
-- require loading, or being allowed to see, who is coming.
CREATE TABLE gatherings (
    id                  uuid PRIMARY KEY,
    circle_id           uuid        NOT NULL REFERENCES circles (id) ON DELETE CASCADE,
    host                uuid        NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    title               text        NOT NULL CHECK (char_length(title) BETWEEN 1 AND 140),
    notes               text        CHECK (notes IS NULL OR char_length(notes) <= 2000),

    starts_at           timestamptz NOT NULL,
    ends_at             timestamptz,
    -- The zone the gathering was *scheduled* in. Not the device's, and not a rendering choice:
    -- an IANA id, so "7pm" keeps meaning 7pm where the host arranged it.
    zone                text        NOT NULL CHECK (char_length(zone) BETWEEN 1 AND 64),
    all_day             boolean     NOT NULL DEFAULT false,

    -- The venue, flattened. Nullable as a group: a gathering may have no place yet.
    venue_label         text        CHECK (venue_label IS NULL OR char_length(venue_label) BETWEEN 1 AND 120),
    venue_lat           double precision CHECK (venue_lat IS NULL OR (venue_lat >= -90 AND venue_lat <= 90)),
    venue_lon           double precision CHECK (venue_lon IS NULL OR (venue_lon >= -180 AND venue_lon <= 180)),
    venue_address       text        CHECK (venue_address IS NULL OR char_length(venue_address) <= 240),
    venue_source        text        CHECK (venue_source IS NULL OR venue_source IN ('SavedPlace', 'ProviderPlace', 'MapPoint')),

    -- The recurrence rule, or nothing. `by_weekday` holds ISO day numbers (1 = Monday).
    recur_freq          text        CHECK (recur_freq IS NULL OR recur_freq IN ('Daily', 'Weekly', 'Monthly')),
    recur_interval      integer     CHECK (recur_interval IS NULL OR recur_interval BETWEEN 1 AND 52),
    recur_by_weekday    smallint[]  CHECK (recur_by_weekday IS NULL OR recur_by_weekday <@ ARRAY[1,2,3,4,5,6,7]::smallint[]),
    recur_until         timestamptz,
    recur_count         integer     CHECK (recur_count IS NULL OR recur_count BETWEEN 1 AND 500),

    lifecycle           text        NOT NULL CHECK (lifecycle IN ('Scheduled', 'Cancelled')),
    visibility          text        NOT NULL CHECK (visibility IN ('Circle', 'InvitedOnly')),
    created_at          timestamptz NOT NULL,
    updated_at          timestamptz NOT NULL,
    cancelled_at        timestamptz,

    CHECK (ends_at IS NULL OR ends_at >= starts_at),
    CHECK ((lifecycle = 'Cancelled') = (cancelled_at IS NOT NULL)),
    CHECK (updated_at >= created_at),
    -- A venue is a label, a point and a source together, or it is absent. Half a venue is not
    -- somewhere anyone can be sent.
    CHECK (num_nonnulls(venue_label, venue_lat, venue_lon, venue_source) IN (0, 4)),
    CHECK (venue_address IS NULL OR venue_label IS NOT NULL),
    -- The rule needs at least a frequency and an interval, or there is no rule.
    CHECK (num_nonnulls(recur_freq, recur_interval) IN (0, 2)),
    CHECK (recur_freq IS NOT NULL OR (recur_until IS NULL AND recur_count IS NULL AND recur_by_weekday IS NULL)),
    -- A series ends by date or by count, never both: two disagreeing answers is a bug waiting.
    CHECK (recur_until IS NULL OR recur_count IS NULL),
    CHECK (recur_by_weekday IS NULL OR recur_freq = 'Weekly')
);
-- The calendar's only query shape: this circle, this window. A gathering is never fetched by
-- "everything in the circle" — that is the read that gets slow and expensive first.
CREATE INDEX gatherings_circle_window_idx ON gatherings (circle_id, starts_at);
-- Recurring gatherings start once and repeat; a window query must consider them whatever their
-- start, so they are kept findable on their own.
CREATE INDEX gatherings_circle_recurring_idx ON gatherings (circle_id) WHERE recur_freq IS NOT NULL;

-- Who was invited, and what they said. `Pending` is a stored value: "invited and hasn't answered"
-- and "not invited" are different facts, and the absence of a row means the latter.
CREATE TABLE gathering_attendees (
    gathering_id        uuid        NOT NULL REFERENCES gatherings (id) ON DELETE CASCADE,
    account_id          uuid        NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    invited_at          timestamptz NOT NULL,
    rsvp                text        NOT NULL CHECK (rsvp IN ('Pending', 'Going', 'Maybe', 'Declined')),
    responded_at        timestamptz,
    PRIMARY KEY (gathering_id, account_id),
    CHECK ((rsvp = 'Pending') = (responded_at IS NULL)),
    CHECK (responded_at IS NULL OR responded_at >= invited_at)
);
-- "What am I invited to?" — the other real query shape.
CREATE INDEX gathering_attendees_account_idx ON gathering_attendees (account_id);

-- "The people at this gathering may see whether I'm on my way to it." One person, one circle,
-- one gathering; revocable, optionally expiring, role-blind. The shape of V005's location grants
-- and V006's trip shares, for the same reason.
CREATE TABLE gathering_shares (
    id                  uuid PRIMARY KEY,
    gathering_id        uuid        NOT NULL REFERENCES gatherings (id) ON DELETE CASCADE,
    circle_id           uuid        NOT NULL REFERENCES circles (id) ON DELETE CASCADE,
    granter             uuid        NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    created_at          timestamptz NOT NULL,
    expires_at          timestamptz,
    state               text        NOT NULL CHECK (state IN ('Granted', 'Expired', 'Revoked')),
    revoked_at          timestamptz,
    CHECK (expires_at IS NULL OR expires_at > created_at),
    CHECK ((state = 'Revoked') = (revoked_at IS NOT NULL))
);
CREATE UNIQUE INDEX gathering_shares_live_idx ON gathering_shares (gathering_id, granter) WHERE state = 'Granted';
CREATE INDEX gathering_shares_circle_idx ON gathering_shares (circle_id, granter) WHERE state = 'Granted';

-- One occurrence that departs from its series: moved, or called off on its own. This is what makes
-- "this occurrence" editable without materialising every other date. `original_start` identifies
-- which occurrence is meant, so the exception survives edits to the rule around it.
CREATE TABLE gathering_exceptions (
    gathering_id        uuid        NOT NULL REFERENCES gatherings (id) ON DELETE CASCADE,
    original_start      timestamptz NOT NULL,
    moved_starts_at     timestamptz,
    moved_ends_at       timestamptz,
    cancelled           boolean     NOT NULL DEFAULT false,
    created_at          timestamptz NOT NULL,
    PRIMARY KEY (gathering_id, original_start),
    CHECK (cancelled OR moved_starts_at IS NOT NULL),
    CHECK (NOT (cancelled AND moved_starts_at IS NOT NULL)),
    CHECK (moved_ends_at IS NULL OR (moved_starts_at IS NOT NULL AND moved_ends_at >= moved_starts_at))
);

-- Something the circle has to get done. `Overdue` is deliberately absent: it is a comparison with
-- the clock, and a stored copy would be wrong until something remembered to update it.
CREATE TABLE tasks (
    id                  uuid PRIMARY KEY,
    circle_id           uuid        NOT NULL REFERENCES circles (id) ON DELETE CASCADE,
    creator             uuid        NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    title               text        NOT NULL CHECK (char_length(title) BETWEEN 1 AND 140),
    notes               text        CHECK (notes IS NULL OR char_length(notes) <= 2000),
    -- Assignment is a kind plus, for Member, an account. A member who leaves becomes Unassigned
    -- rather than leaving a dangling name (see the leave/delete rules in ADR 0044).
    assign_kind         text        NOT NULL CHECK (assign_kind IN ('Unassigned', 'Member', 'WholeCircle')),
    assignee            uuid        REFERENCES accounts (id) ON DELETE SET NULL,
    due_at              timestamptz,
    state               text        NOT NULL CHECK (state IN ('Open', 'Completed', 'Cancelled')),
    completed_by        uuid        REFERENCES accounts (id) ON DELETE SET NULL,
    completed_at        timestamptz,
    gathering_id        uuid        REFERENCES gatherings (id) ON DELETE SET NULL,
    created_at          timestamptz NOT NULL,
    updated_at          timestamptz NOT NULL,
    CHECK ((state = 'Completed') = (completed_at IS NOT NULL)),
    CHECK ((assign_kind = 'Member') = (assignee IS NOT NULL)),
    CHECK (updated_at >= created_at)
);
CREATE INDEX tasks_circle_open_idx ON tasks (circle_id, due_at) WHERE state = 'Open';
CREATE INDEX tasks_assignee_idx ON tasks (assignee) WHERE state = 'Open';

CREATE TABLE shopping_lists (
    id                  uuid PRIMARY KEY,
    circle_id           uuid        NOT NULL REFERENCES circles (id) ON DELETE CASCADE,
    creator             uuid        NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    title               text        NOT NULL CHECK (char_length(title) BETWEEN 1 AND 120),
    archived            boolean     NOT NULL DEFAULT false,
    created_at          timestamptz NOT NULL,
    updated_at          timestamptz NOT NULL,
    CHECK (updated_at >= created_at)
);
CREATE INDEX shopping_lists_circle_idx ON shopping_lists (circle_id) WHERE NOT archived;

CREATE TABLE shopping_items (
    id                  uuid PRIMARY KEY,
    list_id             uuid        NOT NULL REFERENCES shopping_lists (id) ON DELETE CASCADE,
    name                text        NOT NULL CHECK (char_length(name) BETWEEN 1 AND 140),
    -- Free text on purpose: "2", "a dozen", "500g" is how people write lists.
    quantity            text        CHECK (quantity IS NULL OR char_length(quantity) <= 40),
    notes               text        CHECK (notes IS NULL OR char_length(notes) <= 500),
    category            text        CHECK (category IS NULL OR char_length(category) <= 60),
    assign_kind         text        NOT NULL CHECK (assign_kind IN ('Unassigned', 'Member', 'WholeCircle')),
    assignee            uuid        REFERENCES accounts (id) ON DELETE SET NULL,
    completed_by        uuid        REFERENCES accounts (id) ON DELETE SET NULL,
    completed_at        timestamptz,
    added_by            uuid        NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    created_at          timestamptz NOT NULL,
    updated_at          timestamptz NOT NULL,
    CHECK ((completed_at IS NULL) = (completed_by IS NULL)),
    CHECK ((assign_kind = 'Member') = (assignee IS NOT NULL)),
    CHECK (updated_at >= created_at)
);
CREATE INDEX shopping_items_list_idx ON shopping_items (list_id, created_at);

-- A birthday is a day of the year, not a date: month and day are stored separately so no arbitrary
-- year has to be invented, and the year is optional because knowing someone's birthday does not
-- require knowing their age. No contacts permission is involved, here or anywhere.
CREATE TABLE birthdays (
    id                  uuid PRIMARY KEY,
    circle_id           uuid        NOT NULL REFERENCES circles (id) ON DELETE CASCADE,
    -- Either a member of the circle, or a name typed in for someone who has no Cirava account.
    subject_account     uuid        REFERENCES accounts (id) ON DELETE CASCADE,
    subject_name        text        CHECK (subject_name IS NULL OR char_length(subject_name) BETWEEN 1 AND 120),
    month               smallint    NOT NULL CHECK (month BETWEEN 1 AND 12),
    day                 smallint    NOT NULL CHECK (day BETWEEN 1 AND 31),
    year                integer     CHECK (year IS NULL OR year BETWEEN 1900 AND 2200),
    note                text        CHECK (note IS NULL OR char_length(note) <= 280),
    remind              boolean     NOT NULL DEFAULT true,
    added_by            uuid        NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    created_at          timestamptz NOT NULL,
    updated_at          timestamptz NOT NULL,
    CHECK (num_nonnulls(subject_account, subject_name) = 1),
    CHECK (updated_at >= created_at)
);
CREATE INDEX birthdays_circle_idx ON birthdays (circle_id, month, day);

-- A broadcast, not a conversation (ADR 0044): one author, no thread, and it expires. Putting these
-- in a conversation would bury a family's practical notices under chat and keep them long after
-- they stopped being true.
CREATE TABLE announcements (
    id                  uuid PRIMARY KEY,
    circle_id           uuid        NOT NULL REFERENCES circles (id) ON DELETE CASCADE,
    author              uuid        NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    body                text        NOT NULL CHECK (char_length(body) BETWEEN 1 AND 500),
    posted_at           timestamptz NOT NULL,
    expires_at          timestamptz,
    CHECK (expires_at IS NULL OR expires_at > posted_at)
);
CREATE INDEX announcements_circle_idx ON announcements (circle_id, posted_at DESC);
-- The upkeep pass's read: announcements whose time has passed.
CREATE INDEX announcements_expiry_idx ON announcements (expires_at) WHERE expires_at IS NOT NULL;
