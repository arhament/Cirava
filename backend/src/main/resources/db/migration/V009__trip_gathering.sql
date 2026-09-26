-- Phase 15: the trip that is to a gathering (docs/adr/0044).
--
-- Why a column on `trips` rather than a table of its own, or a second kind of trip: there is
-- one trip. Driving to Sunday lunch is the same journey as driving anywhere else, so it uses
-- the same route, the same state machine, the same share grants and the same ETA. The only
-- new fact is *which gathering it is to*, and one nullable reference says that.
--
-- The link is the traveller's own declaration, sent with the start. It is not inferred from
-- the destination coordinate or from a matching label, because a trip that happens to end
-- near a venue is not a trip to it, and guessing would quietly turn "I drove past the hall"
-- into "they are on their way".
--
-- It is never sent back out. `SharedTripDto` has no gathering field: a circle that may see
-- the trip does not thereby learn which gathering it is for, since the people invited to an
-- invite-only gathering and the circle a trip is shared with are not the same set of people.
-- The column exists so the *server* can answer "is this attendee on their way", and nothing
-- else reads it.
ALTER TABLE trips ADD COLUMN gathering_id uuid REFERENCES gatherings (id) ON DELETE SET NULL;

-- SET NULL, not CASCADE: cancelling a gathering must not delete somebody's live journey.
-- They are still driving; they have merely stopped driving to an event that exists.

-- The gathering screen's read: the trips of these attendees to this gathering. Partial,
-- because the overwhelming majority of trips are to nowhere in particular and this index
-- has no business holding them.
CREATE INDEX trips_gathering_idx ON trips (gathering_id, account_id)
    WHERE gathering_id IS NOT NULL;
