# Phase 15 — Events, shared calendar and family planner

**Status:** Plan (audit complete, no code written)
**Audited at:** `2659752` — Phase 14: Establish navigation trips and ETA, working tree clean
**Date:** 2026-09-26

## 1. What the audit found that changes the design

Four findings below are not details; each one would have produced duplicate or wrong
architecture if the phase had started with migrations.

### 1.1 "Event" is already taken, twice

| Existing name | What it is | Where |
|---|---|---|
| `CiravaEvent` | The **notification** event — `EventId`, `EventCategory`, `EventPriority`, `EventKind`, recipient, actor (Phase 7, ADRs 0016–0018) | `shared/.../domain/event/` |
| `CircleEvent` | A circle **domain** event (membership changed, invitation accepted) | `shared/.../domain/circle/CircleEvent.kt` |
| `outbox_events` | The **transactional outbox** row (ADR 0035) | `backend/.../events/` |

A calendar entity called `Event` would collide with all three, in the same modules, in
code that already reads `EventCategory` and `EventKind` constantly. **The planner's
calendar entity is therefore `Gathering`** — which is not a workaround but the product's
own word for it.

### 1.2 The product already designed this, as Gatherings

`PRODUCT.md` carries a full Gatherings design (written for the old Phase 8 slot): a
lifecycle, venues that may be saved places or ad-hoc pins, attendees with RSVP
(Going / Maybe / Can't), a **per-attendee sharing choice separate from attendance**, a
host policy for arrival announcements, opt-in ETA, and a **temporary sharing grant scoped
to the gathering that expires with it**. Phase 15 implements that design rather than
inventing a parallel one.

Two of its decisions are **superseded and must be corrected in the same commit**, or the
docs will contradict the code:

- *"Navigate — hands off to the user's own navigation app via a platform intent. Cirava
  does not rebuild turn-by-turn navigation."* Phase 14 built real turn-by-turn on the
  Navigation SDK (ADR 0043). A gathering now hands a `NavigationDestination` to Cirava's
  own trip flow.
- *"Arrival — detected by a geofence registered only for accepted attendees."* Geofences
  need `ACCESS_BACKGROUND_LOCATION`, which `docs/ROADMAP.md` §3 records as the largest
  outstanding privacy decision and deliberately defers. Phase 14's `ArrivalPolicy`
  (accuracy-widened radius, confirmations, stationary requirement, hysteresis) already
  decides arrival from a running trip, with no new permission. **Arrival comes from a
  trip, and only from a trip.** A gathering nobody started a trip to has arrival state
  `NotStarted`, which is honest.

### 1.3 Saved places are private and device-local, so a venue cannot reference one

`PlaceScope` has exactly one value — `Private` — and places live in
`KeystorePlaceRepository`, encrypted on the device. The server has never seen them. A
gathering venue therefore **cannot** be a foreign key to a place; it must be a compact
venue the circle owns, stored server-side.

This is a deliberate and *narrow* departure from Phase 14, and the ADR must say so
plainly: **trips store no coordinate; gatherings store the venue's coordinate.** The
justification is that they are different facts. A trip's geometry is one person's live
movement; a venue is a fixed address the host deliberately invited people to, and
attendees cannot navigate to a place the server refuses to hold. What stays absent is
everything else — no attendee coordinates, no routes, no polylines, no arrival traces.

### 1.4 Messaging has no server side yet, so announcements cannot ride it

Phase 10 messaging is device-local: `MessagingSyncGateway` and `RemoteMessagingDelivery`
are interfaces with **no binding**, and `docs/ROADMAP.md` §15 says messaging sync was
meant to land in this phase "because events and conversations share the fan-out path".

That makes "reuse messaging for announcements" impossible as stated — there is nothing
delivering messages between devices today. The resolution taken here:

- An announcement is a **distinct durable circle object** (the master prompt permits
  exactly this for broadcast semantics), delivered by the **outbox → RealtimeHub → FCM**
  path that Phases 11–12 already run and that trips already use.
- Binding full messaging sync is **out of scope for Phase 15** and stays on the roadmap.
  It is a phase-sized piece of work (conversation reconciliation, ordering, read state,
  delivery receipts) and bolting it on here would put two large subsystems in one commit.

## 2. What is reused, unchanged

Nothing in this list is re-implemented. Anything that needs a new capability is listed in
§3 as an extension of the existing thing.

| Need | Existing component |
|---|---|
| Who may do what | `PermissionEvaluator` + `Action` / `Basis` / `DenialReason`, replayed server-side by `CircleAuthority.context` over rows |
| Authorization test parity | `AuthorizationGolden` table + `CircleAuthorityParityTest` |
| Per-object consent | `TripShareGrant` + `TripGrantPolicy` shape (granter → circle → *this object*, revocable, optionally expiring) |
| Realtime fan-out | `RealtimeHub` (`/v1/realtime`, Redis bridge, poll mode), frames in `RealtimeServerFrame` |
| Durable delivery | `OutboxWriter` / outbox dispatcher (ADR 0035) |
| Retry safety | `IdempotencyStore` (`Idempotency-Key`, claim → complete → replay) |
| Notifications | `CiravaEvent` pipeline, channels, quiet hours, budgets, typed `EventTarget` deep links |
| Push wake-ups | FCM binding from Phase 11e |
| Navigation | `NavigationDestination` → `RoutePlanningGateway` → `TripController` → `GoogleNavigationBoundary` |
| Arrival | `ArrivalPolicy`, `TripProgress`, `EtaSnapshot` |
| Location visibility | `ViewLocation` + `LocationShareGrant`; the location cloud |
| Encrypted local cache | `KeystoreRecordFile` (AES-256-GCM, associated-data bound, atomic, fail-closed) |
| API conventions | `/v1` additive routes, `ApiException` + `ErrorCode` + wire `Reasons`, `RateLimitPolicy` |
| Migrations | Flyway `V00N__name.sql`, never edited once committed |

## 3. Extensions to existing abstractions

- **`Action`** gains planner verbs (§5). **`Basis`** gains `GatheringAttendee` and
  `GatheringGrant`. **`DenialReason`** gains the matching refusals. **`Resource`** gains
  `GatheringResource(circleId, gatheringId)` and `TaskResource(circleId, taskId)` —
  following Phase 14's lesson that the *rule* must be able to check the object's id
  rather than trusting the caller's lookup.
- **`EventCategory`** (notifications) gains `Planner`. One category, not four: the
  existing preference codec, channels and quiet-hours policy all key off it, and four
  near-identical categories would multiply settings for no user benefit. Sub-kinds live
  in `EventKind` where they already belong.
- **`RealtimeServerFrame`** gains planner frames alongside `trip`/`tripEnded`.
- **`CircleAuthority.context`** gains an optional gathering/task id, exactly as it gained
  `trip` in Phase 14.

## 4. Domain model (Checkpoint A)

All pure, in `shared`, taking `now` as an argument, no Android and no provider types.

```
Gathering(id, circleId, host, title, notes?, window: TimeWindow, venue: Venue?,
          state, visibility, createdAt, updatedAt, cancelledAt?, recurrence?)
TimeWindow(startsAt: Instant, endsAt: Instant?, zone: ZoneId, allDay: Boolean)
Venue(label, coordinate, address?, source: VenueSource)      // compact, Cirava-owned
Attendee(gatheringId, accountId, invitedAt, rsvp: Rsvp, respondedAt?)
Rsvp = Pending | Going | Maybe | Declined                     // absence is never inferred
GatheringShareGrant(granter, circleId, gatheringId, …)        // TripShareGrant's shape
ArrivalState = NotStarted | EnRoute | Arrived | NotSharing | Unavailable
Task(id, circleId, creator, title, notes?, assignee: Assignment, dueAt?, state, …)
Assignment = Unassigned | Member(AccountId) | WholeCircle
TaskState = Open | Completed | Cancelled                      // Overdue is derived
ShoppingList(id, circleId, title, …) / ShoppingItem(id, listId, name, quantity?, …)
Birthday(id, circleId, subject: BirthdaySubject, day: MonthDay, year?, …)
Announcement(id, circleId, author, body, postedAt, expiresAt?)
```

Deliberate choices, each with a reason:

- **`TimeWindow` carries its own `ZoneId`.** An event created while travelling keeps the
  zone it was scheduled in; the device zone is a rendering concern. `Instant` + `ZoneId`
  is canonical, never a local-time string.
- **No `Draft`/`InProgress` state is stored.** The master prompt says not to force a state
  machine where timestamps are the truth. `Scheduled → Cancelled` is the only durable
  transition; "in progress" and "completed" are derived from `TimeWindow` against `now`,
  so they cannot drift. `Overdue` for tasks is derived for the same reason.
- **`Rsvp.Pending` is a real value**, not a missing row, because "we do not know" and "not
  invited" must not be the same answer.
- **Recurrence is a rule, expanded on read** within a bounded window — never thousands of
  rows. `Recurrence(freq, interval, byWeekday, until?, count?)`, plus an
  **exception/override table** so "this occurrence" edits are representable. No string
  parser, and no RRULE text.

## 5. Authorization actions

```
ViewGathering        CreateGathering     EditGathering      CancelGathering
RespondToGathering   ManageAttendees     ViewGatheringArrival
ViewPlanner          ManageTask          CompleteTask
ManageShoppingList   ViewAnnouncement    CreateAnnouncement
```

Rules that need stating because they are where this goes wrong:

- **Circle membership is not edit access.** Viewing is membership-gated; creating is
  membership-gated; **editing and cancelling are the host's**, with owner/admin able to
  cancel (a circle must be able to remove something inappropriate) and *not* to rewrite.
- **`RespondToGathering` is the invitee's alone**, and only if invited. An uninvited
  member cannot manufacture an RSVP.
- **`ViewGatheringArrival` is separate from `ViewLocation` and `ViewTrip`.** Attending
  something never implies being followed to it. Arrival state resolves through an explicit
  `GatheringShareGrant`, per gathering, exactly as ADR 0043 did per trip. A grant for one
  gathering does not open another, and the rule checks the id.
- Every new action gets golden cases and backend parity, including the negative
  cross-grant cases (`a location grant never unlocks a gathering`, and the reverse).

## 6. Backend (Checkpoint B)

**`V007__planner.sql`**: `gatherings`, `gathering_attendees`, `gathering_shares`,
`gathering_exceptions`, `tasks`, `shopping_lists`, `shopping_items`, `birthdays`,
`announcements`. Every table: uuid PK, circle FK `ON DELETE CASCADE`, timestamps,
CHECK constraints mirroring the domain's invariants, and indexes for the two real query
shapes — *this circle's window* and *this member's assignments*.

- **Bounded queries only.** Calendar reads take an explicit `from`/`to`; Today takes the
  day. There is no "fetch the circle's planner" endpoint, because that is the query that
  gets slow and expensive first.
- **Outbox on commit**, never before: `GatheringCreated/Updated/Cancelled`, `RsvpChanged`,
  `TaskCreated/Updated/Completed`, `ShoppingItemChanged`, `AnnouncementPosted`.
- **Idempotency** on every mutation via the existing store, so a retried create is the
  same gathering and a double-tapped checkbox is one completion.
- **Conflict resolution**: server `updated_at` with a row version; last-writer-wins on
  scalar fields, and **completion is idempotent rather than a race** (completing an
  already-completed task returns the existing completion, it does not toggle).
- **Deletion**: circle deleted or dissolved → cascade; member leaves → their assignments
  become `Unassigned`, their RSVPs become `Declined`, and their authored announcements are
  removed; account deletion joins the existing grace-period sweep. Announcements past
  `expiresAt` are dropped by the same upkeep pass that expires trip shares.

## 7. App (Checkpoints C–F)

`CiravaDestinations.Main` gains `PLANNER` with `TODAY`, `CALENDAR`, `GATHERINGS`,
`TASKS`, `SHOPPING`, `BIRTHDAYS`, and detail routes. Today is the default.

- **Today answers "what is happening today?" in one screen**, assembled by a pure
  `TodayAssembler` over already-fetched windows — not its own queries.
- **Offline is stated, never implied.** A pending mutation renders as `Saving` /
  `Waiting to sync` / `Failed`, using `KeystoreRecordFile` for the local cache. Nothing
  claims to be saved on the server until the server said so.
- **Event → Navigate** builds a `NavigationDestination` from the venue and calls the
  existing trip flow. `GatheringService` computes no routes and creates no second trip.
- **Leave-by** is offered only when a route is fresh enough to stand behind, reusing
  `EtaSnapshot`'s source and freshness. No new estimator.

## 8. Out of scope, with reasons

- **Binding messaging sync** (§1.4) — a phase of its own; stays on the roadmap.
- **Geofenced arrival** — needs `ACCESS_BACKGROUND_LOCATION`; arrival comes from trips.
- **Google/device calendar sync and `CalendarContract`** — Cirava's shared calendar is
  native and must not require a Google account or a calendar permission. A clean export
  boundary is left for later.
- **Contacts permission for birthdays** — birthdays are entered in Cirava, full stop.
- **The AI assistant** — only the service boundaries are kept clean so a future assistant
  queries authorized services rather than tables.
- **Non-Cirava invitees** (expiring links) — needs the security review PRODUCT.md already
  requires.

## 9. Checkpoint A scope (next action)

`shared` only, no backend and no UI:

1. `domain/planner/` — `Gathering`, `TimeWindow`, `Venue`, `Attendee`, `Rsvp`,
   `Recurrence` + deterministic expansion, `Task`, `ShoppingList`/`ShoppingItem`,
   `Birthday`, `Announcement`, `ArrivalState`, `GatheringShareGrant` + policy.
2. `Action`/`Basis`/`DenialReason`/`Resource` additions and the `PermissionEvaluator`
   branches.
3. Golden cases for every new action, including the cross-grant negatives and the
   wrong-id case.
4. Tests: recurrence expansion (including DST transitions, month-end, all-day and
   midnight boundaries), RSVP transitions, task lifecycle, derived `Overdue`/in-progress,
   arrival-state mapping, and the authorization matrix.

Checkpoint A ends with `:shared:test` green and no other module touched.
