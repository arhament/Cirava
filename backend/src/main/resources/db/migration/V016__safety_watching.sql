-- Phase 18 (Safety 2.0): what a safety session is watching for its own completion.
--
-- Until now a session ended one of three ways: the person said they were fine, they cancelled, or
-- the deadline passed and the sweep marked it Missed. There was no fourth way -- *arriving* -- which
-- is the one that matters most, because a check-in that stays open after somebody gets home is a
-- check-in that is about to raise an alert about nothing.
--
-- Two nullable references, at most one of them set:
--
--   destination_place_id  a saved place on the subject's own phone. The server stores the id and
--                         never the coordinate: the device evaluates its own geofences and publishes
--                         `PlaceEntered` naming the place (docs/adr/0046, gap C). This column is
--                         what turns that fact into "they arrived where they said they were going".
--
--   trip_id               a Phase 14 trip. The trip already holds destination, ETA, ETA source and
--                         progress, so a monitored journey reuses all of it rather than growing a
--                         second notion of "where they were going".
--
-- **Deliberately not foreign keys**, for the reason the `session_id` on `safety_alerts` already
-- records: these point at things with their own, shorter retention. A place can be deleted and a
-- trip swept away long before anybody stops caring that a session existed. A CASCADE would delete
-- safety history as a side effect of tidying a place list, which is the opposite of what safety
-- history is for. An id of something that may no longer exist is what this honestly is, and a
-- session whose target has vanished simply loses its automatic completion and falls back to its
-- deadline.

ALTER TABLE safety_sessions
    ADD COLUMN destination_place_id uuid,
    ADD COLUMN trip_id              uuid;

-- At most one. A session watching both a place and a trip would have two sources of truth for the
-- same question, and the first one to answer would silently win.
ALTER TABLE safety_sessions
    ADD CONSTRAINT safety_sessions_one_target
    CHECK (destination_place_id IS NULL OR trip_id IS NULL);

-- A Journey is the kind that goes somewhere. A CheckIn may name a place too -- "I'll be at the gym
-- by seven" is a check-in with a destination -- so this is not restricted by kind.

-- The sweep and the arrival path both ask "which active sessions is this subject running?", so the
-- index is on the question actually asked. Partial, because an ended session can never complete.
CREATE INDEX safety_sessions_active_target_idx
    ON safety_sessions (subject_id, destination_place_id)
    WHERE state = 'Active' AND destination_place_id IS NOT NULL;

CREATE INDEX safety_sessions_active_trip_idx
    ON safety_sessions (trip_id)
    WHERE state = 'Active' AND trip_id IS NOT NULL;
