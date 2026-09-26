# ADR 0044 — Events, the shared calendar and the family planner

**Status:** Accepted (implemented in Phase 15; no new external provider, no new credential)
**Date:** 2026-09-26

## Context

Phases 12–14 made Cirava able to say where people are, whether they are driving, and when
they will arrive — each under its own explicit, revocable consent. What a family actually
organises itself around, though, is not positions. It is *plans*: Sunday lunch, the school
run, who is bringing bread, whose birthday it is next week.

This is the part of the product where competitors are at their worst. A shared calendar is
normally either a thin wrapper over somebody else's account, or a surveillance surface with
a calendar drawn on it: "Ben is 12 minutes late for dinner" is a sentence no software should
generate about a member of somebody's family. Phase 15 had to add real planning without
adding either of those.

It also had to add it *without a second of everything*. By Phase 15 the codebase already has
one authorization evaluator, one realtime hub, one outbox, one location engine, one trip
model, one notification pipeline and one keystore file format. A planner that brought its own
copies of those would be the phase where the architecture stopped being an architecture.

## Decisions

1. **The gathering is the object, and it is the circle's.** One row per gathering, held in
   Cirava's own `gatherings` table (V007) with a title, a window, an optional venue, a
   lifecycle and a visibility. Not a mirror of a Google Calendar event, not a row that only
   makes sense while some account is linked. Google Calendar integration is explicitly **not**
   a dependency: a family whose plans live inside Cirava must be able to use it with no third
   party involved at all. Importing from elsewhere can be added later precisely because the
   gathering is Cirava's own object and not a projection of someone else's.

2. **A recurring gathering is one row and a typed rule, expanded on read.** `Recurrence`
   holds a frequency, an interval, weekdays for weekly rules, and an end (`until` or `count`);
   `RecurrenceSchedule.expand` produces occurrences inside a window, with
   `RecurrenceException` applied on top for "just that one Tuesday". Materialising occurrences
   as rows would mean a table that grows without bound and an edit that has to find and rewrite
   hundreds of children.

   Monthly occurrences are computed **from the seed**, never chained from the previous one.
   Chaining is what makes a 31st drift: January 31 clamps to February 28 and then every
   subsequent month inherits the 28th, so a rule about month ends silently becomes a rule about
   the 28th. That bug was written and caught here; the seed-based form is the fix and the test
   pins it.

3. **Attending is not being followed there.** `Rsvp` and the arrival share are two separate
   decisions with two separate controls, and the screen keeps them visibly apart. Saying "I'll
   be there" is not agreeing to be watched on the way, and a single control that did both would
   be exactly the dark pattern this product exists to refuse.

   The consent is `GatheringShareGrant`: one person, one circle, **one gathering**, role-blind,
   revocable, expiring with the occasion by default (its end plus a 30-minute arrival grace).
   It is the fourth grant of the same shape — `LocationShareGrant` (0012), `DrivingShareGrant`
   (0025), `TripShareGrant` (0043) — and none of them substitutes for another. Willingness to
   be seen approaching Friday's dinner is not willingness to be tracked to next month's
   appointment.

4. **Arrival has five states, and the distinctions are the point.** `NotStarted`, `EnRoute`,
   `Arrived`, `NotSharing`, `Unavailable`. A product that collapses these tells families things
   that are not true: that someone chose not to share when their phone merely lost signal, or
   that they are not coming when they simply have not set off. `ArrivalVisibility.resolve`
   takes the evaluator's answer as a *parameter* rather than deciding it, so there is no second
   opinion here to drift from the first.

   **Nothing computes or displays "late".** A person whose whereabouts are unknown is not
   thereby failing, and a family-safety product that nags on incomplete data trains people to
   distrust it. There is no lateness field, no lateness threshold and no lateness notification
   anywhere in Phase 15.

5. **Event → place → navigation is a handoff, not a feature.** `GatheringNavigation`
   turns a venue into the `NavigationDestination` Phase 14 already understands and hands it to
   the existing trip flow: same route service, same state machine, same ETA sources, same
   share grants, same guidance boundary. No route is computed in the planner, no second trip
   type exists, no second destination model exists, and the planner never starts a journey —
   the person presses Start on the trip surface themselves.

   Two details inside the handoff are decisions rather than mechanics:

   - **The destination is named after the venue, never the gathering.** A destination label is
     the one part of a trip its viewers are shown, and the people a traveller shares a trip
     with are not necessarily the people who were invited. "Mum's 60th" would travel further
     than the host ever agreed to; "Gulberg community hall" is where they are going and is all
     a trip needs to say.
   - **The gathering link exists only where the consent does.** `DestinationSource.Event` and
     the gathering id are set only when the traveller turned the sharing switch on. With it
     off, this is an ordinary journey to a place, the venue keeps its own provenance, and
     nothing is uploaded with which anybody could be told about it.

6. **A trip knows which gathering it is to; a gathering never guesses.** One nullable
   `trips.gathering_id` (V009) carries the traveller's own declaration. Cirava deliberately
   does **not** match journeys to events by coordinate proximity or by label, because a trip
   that happens to end near a venue is not a trip to it, and guessing would turn "I drove past
   the hall" into "they're on their way". The server checks the traveller is host or attendee
   of the gathering they named, and reports one they cannot see as absent rather than forbidden,
   so the call cannot be used to discover whether an invite-only gathering exists.

   The column travels one way only. `SharedTripDto` has no gathering field, so a circle that
   may watch a trip does not thereby learn which gathering it is for: the invitation list of an
   invite-only gathering and the audience of a trip are different sets of people.

7. **A trip to a gathering is reported to the server even with no circle audience — and only
   then.** Ordinarily a trip nobody was chosen for is not uploaded at all, because uploading a
   journey nobody may see would be collection for its own sake. A journey to a gathering the
   traveller agreed to be seen on is the single exception, because reporting it is what makes
   that agreement mean anything. Even then **no circle share is created**: who may look is
   decided by the gathering's grant, and `trip_shares` stays empty.

8. **Reminders are sent by the server, not scheduled on the phone.** Three reasons, and the
   third decides it: an exact alarm on Android 13+ needs `SCHEDULE_EXACT_ALARM`, a permission
   Google restricts to apps whose core function is alarms and which Cirava has no business
   holding; an inexact alarm or a WorkManager job would be a second scheduling mechanism in an
   app that deliberately has none (ADR 0024 evaluates safety deadlines on reads); and a phone
   that is off or out of signal when the reminder is due would simply miss it.

   The sweep rides the existing five-minute maintenance pass, claims rows with
   `FOR UPDATE SKIP LOCKED` and a `reminder_sent_at` marker so two instances cannot remind
   anybody twice, and reminds only the people who said they were coming, plus the host —
   telling somebody who *declined* that the thing they declined is starting soon is how people
   learn to turn notifications off. Recurring gatherings are excluded with their reason:
   reminding one occurrence needs per-occurrence state, and V008's index says so rather than
   pretending.

9. **Tasks, shopping, birthdays and announcements are one category, not four.** They are the
   rest of what a family planner is, and they are deliberately small: a task has a title, an
   optional assignment and three states; a shopping item has a name and a tick; a birthday is
   a month and a day, **typed in by hand**. Cirava does not request the Contacts permission to
   find birthdays — reading a person's entire address book to learn four dates a year is not a
   trade any family should be asked to make. Announcements expire, because a notice board
   nobody prunes is a notice board nobody reads.

   One `EventCategory.Planner` covers all of it in the notification pipeline, with one
   preference. Four categories would be four switches for one idea.

10. **Every planner authorization goes through the one evaluator, on rows.** Thirteen new
    `Action`s, three new `Resource` shapes, three new `Basis` values and six new
    `DenialReason`s — and not one `if (role == …)` in the service. `CircleAuthorityParityTest`
    replays all thirteen against real database rows, so the app's rules and the server's rules
    cannot diverge without the build failing. When that guard caught a resource shape the
    parity harness did not know named a target — silently excluding every
    `ViewGatheringArrival` case — it failed the action-coverage assertion, which is exactly what
    it is for.

11. **Offline changes are kept, not merely labelled.** A change that cannot leave the phone
    goes into `KeystorePlannerOutbox` — the same AES-256-GCM, associated-data-bound,
    fail-closed file format as the rest of the app's local state, because the queue holds the
    same data the planner does. It collapses by intent (answering "going" then "can't" leaves
    the later answer), is bounded oldest-out-first, and is replayed oldest-first when the phone
    is back.

    Replaying is safe because of the id: every operation carries the id the *device* generated,
    and every server write keyed on one is idempotent, so a queue draining after a tunnel
    cannot produce two dinners or un-tick a task. Editing a gathering is deliberately **not**
    queueable — an edit built on a stale read is what the version check exists to refuse, and
    queuing it would replay that refusal later instead of saying so now.

12. **Realtime uses the hub that exists.** `RealtimeServerFrame.Planner(circleId, kind, id)`
    carries an identifier and a kind, never content, and rides the Phase 12 WebSocket with its
    Redis bridge. Events are emitted from the transactional outbox *after* the durable write
    commits; Redis is a transport and never a source of truth.

## Consequences

- A family can plan entirely inside Cirava, with no third-party calendar account involved.
- "Who is coming, and are they on their way" is answerable, per person, only where that person
  said so, and only for the gathering they said it about.
- Nothing in the product produces the sentence "X is late".
- The planner added no new external provider, no new credential, no second scheduler, no
  second realtime stack, no second location collector and no second trip model.
- Two things that were quietly untrue before checkpoint F are not now: the sharing switch
  opened "off" while the grant was live, and an attendee reading their own line saw "not
  sharing their journey" while sharing.
- Reminders for recurring gatherings are not sent yet, deliberately and visibly.

## Alternatives rejected

- **Google Calendar as the store.** Rejected: it makes a third-party account a precondition
  for the feature, and makes Cirava's own planning surface a projection it does not control.
  Import remains possible later exactly because this was rejected.
- **Materialised occurrence rows for recurrence.** Rejected: unbounded growth, and an edit that
  has to rewrite hundreds of rows.
- **Matching trips to gatherings by proximity.** Rejected: it converts "drove past" into "on
  their way", which is a false statement about a person.
- **A lateness signal.** Rejected on product grounds. There is no honest version of it on
  incomplete data, and a dishonest one costs the trust the whole product is built on.
- **Device alarms for reminders.** Rejected: a restricted permission Cirava should not hold, a
  second scheduler, and a reminder that a flat phone silently misses.
- **A separate arrival-sharing consent per circle rather than per gathering.** Rejected: it is
  the occasion, not the audience, that a person is agreeing about.
- **Putting the gathering id on `SharedTripDto`.** Rejected: it would leak invite-only
  membership to a trip's audience.

## What is deliberately absent

No lateness, no attendance scoring, no "who hasn't answered yet" nagging, no location history
built from arrivals, no Contacts permission, no second messaging system for announcements, no
coordinates in a notification, no gathering title in a notification, and no planner data in a
log line — every free-text-bearing planner type overrides `toString`.
