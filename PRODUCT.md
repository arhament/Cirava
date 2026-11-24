# Cirava — Product Definition

Cirava is a private safety, location and coordination app for families and friends.

It exists to answer one human question — *"are the people I care about okay?"* — without
creating the anxiety, resentment or surveillance dynamic that question usually brings.

## The promise

> I know what Cirava knows.
> I know who can see me.
> I know when information is stale.
> I know why I received an alert.
> I control my privacy.
> And when something important happens, Cirava helps me act.

Every feature is judged against whether it makes that promise more true.

## Positioning

Cirava competes on **trust**, not on tracking capability. Incumbents in this category
have well-documented weaknesses around data handling, stale-location honesty, battery
cost and the experience of the person *being* located (see `COMPETITIVE_ANALYSIS.md`,
where each claim is marked verified or hypothesis). Cirava's strategy is to treat those
as product requirements rather than acceptable trade-offs.

We use competitors as reference points for problems, never as templates for solutions.
We do not copy competitor UI, wording, branding or implementations.

## Pillars

1. **Truth-in-location** — never present a position as more certain or more current than
   it is. Availability and freshness are modelled as separate facts
   (`domain/location/`), so "available but stale" is representable and visible. Since
   Phase 5 every sample carries capture time *and* receipt time, the accuracy mode the
   OS actually granted, the platform's own accuracy radius or none, its source or
   `Unknown`, and the mock flag — and the screen says "Last known position, 18 min ago"
   rather than drawing a dot (ADR 0009).
2. **Consent-symmetric privacy** — being located is as visible as locating. Mutual
   visibility by default and an undisableable view audit log (ADR 0003).
3. **Graduated autonomy** — permissions trend toward more freedom over time. "Parent"
   does not mean "everything" and "teen" does not mean "nothing".
4. **Data dignity** — minimum collection, minimum retention, transparent use, real
   deletion and export. Cirava's business will never be built on selling location data.
5. **Battery intelligence** — adaptive, context-aware collection. Prefer OS-managed
   primitives (geofences, activity recognition) over continuous polling.
6. **Notification intelligence** — distinguish *important* from *interesting*. Alert on
   anomalies, not on every event.
7. **Self-healing reliability** — detect degraded tracking (OEM restrictions, battery
   optimisation, revoked permissions) and say so honestly with a route to fixing it.
8. **Safety-first design** — safety is always reachable in one action, hard to trigger
   accidentally, and never claims capabilities it does not have.

## Cirava Product Principles / Feature Approval Gate

Every significant feature must pass **all** of the following before it is built. A
feature that fails any gate is redesigned or dropped — not shipped with a caveat.

**1. Promise alignment.** Does it make at least one line of the product promise more
true? A feature that only adds capability without adding clarity or trust does not pass.

**2. Honesty.** Can it be implemented without ever implying something the system does not
actually know? If it needs to imply freshness, certainty, delivery or safety coverage it
cannot guarantee, it fails.

**3. Consent legibility.** Can an affected person tell, without going looking, that this
feature is operating on them and who can see the result? Features that observe people
must be visible to the observed.

**4. Abuse resistance.** How does this behave in the hands of a controlling partner,
parent or peer? If it enables covert monitoring, it fails outright — no setting, tier or
role may turn visibility off.

**5. Minimum data.** Does it collect and retain the least it can? If it needs more data
than its own function requires, it fails.

**6. Battery and reliability cost.** Is the cost known, bounded, and justified by the
value? "We'll measure later" is acceptable at design time only if a measurement plan
exists before release.

**7. Notification worthiness.** If it notifies, does it earn the interruption? Can it be
grouped, digested, or made anomaly-triggered instead?

**8. Degradation behaviour.** What does it do offline, with stale data, with permission
denied or revoked, after process death, and under OEM background restriction? Undefined
behaviour in any of these is an incomplete feature.

**9. Accessibility.** Does it work with a screen reader, at 200% type, with reduced
motion, and without relying on colour alone? Safety signals especially.

**10. Verifiability.** Can it be tested? Safety-critical features carry a higher
standard and need failure-path tests, not just happy-path.

**11. Honest scope.** Does it avoid claiming emergency or third-party capability that is
not actually implemented and legally supported?

**12. Net simplicity.** Does the product get easier to understand with this in it? Do not
build for feature-count parity. We want better outcomes, not more features.

## Roadmap

Phases are dependency-ordered. Do not implement a later phase while an earlier
dependency is unresolved.

| Phase | Scope | Status |
|---|---|---|
| 0 | Foundation — architecture, security principles, design system, testing | ✅ Complete |
| 1 | Product/UX foundation — principles, state model, primitives, docs | ✅ This milestone |
| 2 | Identity — onboarding, accounts, authentication, sessions, recovery | 3a ✅ client infrastructure, onboarding, session gate, secure store, sign-out. 3b (functional sign-in) requires a backend — see `SECURITY.md` |
| 3 | Circles — creation, invitations, roles, permissions, membership | ✅ Domain, state machines, permission boundary, invitations, local repository, overview/create/detail/invite UI. Delivery and multi-account collaboration require a backend — `SECURITY.md` |
| 4 | Location — permission flows, foreground/background, freshness, battery | ✅ Foreground engine, Truth-in-Location model and screen, permission flow, sampling policy, location-sharing grant boundary (`ViewLocation`), telemetry. Background collection, sharing controls, and any second person seeing a position REQUIRE BACKEND — `SECURITY.md`, ADRs 0009–0012 |
| 5 | Map + Places — live map, member states, saved places, geofences | ✅ Maps Compose behind one adapter, truthful own-location marker, grant-gated member markers (no producer yet), private saved places encrypted on device, map-pick and save-my-position creation, rename/move/delete. Tiles need a restricted key (EXTERNAL PROVIDER REQUIRED); Places search is Phase 6b; geofences are a later phase — ADRs 0013–0015 |
| 6 | Safety — SOS, check-ins, trip monitoring, safety rules | ✅ Foundation (Phase 8): explicit safety sessions (check-in / journey label) and alerts (missed check-in, help requested) with exhaustive state machines, subject/audience authorization on the existing evaluator, encrypted local persistence with minimum retention, deadlines evaluated on reads/foreground/ticker (no alarms), `Urgent` events on a dedicated safety channel through the Phase 7 pipeline, calm safety home / start / alert / settings screens. Reaching anyone else's phone, deadlines while the app is closed, and acknowledgements from other devices REQUIRE BACKEND (`SafetySyncGateway`); emergency services never called; trip intelligence and geofences are later phases — ADRs 0019–0022 |
| 7 | Notifications — priorities, grouping, digests, budgets | ✅ Typed events from real producers, pure policy (switches → dedup → in-app → quiet hours → budget → grouped delivery) with named reasons, three channels, privacy-safe templates, typed re-authorized deep links, contextual permission flow, settings screen. Remote push delivered in 11e (a wake-up, never content — ADR 0036); digests PLANNED; safety bypass (`Urgent`) delivered in Phase 8 — ADRs 0016–0018, 0022 |
| 8 | Gatherings — events, RSVP, navigation handoff, arrival | Built; state in docs/ops/launch-checklist.md |
| 9 | Driving — trip detection, ETA, summaries, coaching | ✅ Foundation (Phase 9): user-started driving mode with a deterministic, explainable evidence policy over the existing location engine (`Unknown · NotDriving · PossibleDriving · LikelyDriving · UserStarted`), neutral movement buckets, phone-use awareness as permission-free counts, circle-scoped driving-share grants consent-gated like location, encrypted summary-only retention (no route), driving events through the Phase 7 pipeline, calm home/settings screens. No background or passive detection, sensors, navigation, crash detection, scoring or remote status — `DrivingSyncGateway` is an interface only; REQUIRE BACKEND / later platform decisions — ADRs 0023–0026 |
| 10 | Connection — messaging, shared lists, coordination | ✅ Foundation (Phase 10): text messaging on the circle relationship — one conversation per circle reconciled from membership (join-forward history, removed members lose it at once), private conversations only between active co-members (one per pair, no search), authorization on the one evaluator with roles never read, encrypted per-conversation persistence with deterministic recovery and retention, sign-out wiping files and key, offline-first sends that honestly wait, own-message edit, delete for me / for everyone (pending), reactions, local read state and unread counts, read-receipt sharing as an opt-in, drafts, pin/mute/archive, local people labels, messaging events through the Phase 7 pipeline with body-free notifications. `MessagingSyncGateway` / `RemoteMessagingDelivery` are interfaces only — sending to anyone, receiving, push, presence/typing, others' read receipts, display names, media, search and end-to-end encryption REQUIRE BACKEND / later platform decisions; shared lists and coordination are later — ADRs 0027–0030 |
| 11 | **Production Backend + Account/Identity Platform** — shared Kotlin domain and one `PermissionEvaluator` on both sides; Ktor modular monolith on PostgreSQL/PostGIS + Redis with a transactional outbox; real accounts (verified-email bootstrap, passkeys via Credential Manager ↔ WebAuthn, optional Google IdP), Cirava-issued sessions with rotating device-bound refresh, device management, recovery, deletion, rate limits, audit events; server-authoritative circles/membership/invitations with server `joinedAt`; FCM bound to the existing notification pipeline; first HTTPS deployment. Sub-phases 11a–11e, each a gated commit — `docs/ROADMAP.md` §5, ADRs 0031+ | In progress — 11a (shared domain, ADR 0031), 11b (backend foundation; ADRs 0032, 0035) 11c (accounts, email-code and passkey sign-in, device-bound rotating sessions, device list, deletion, audit; ADR 0033) 11d (server circles, memberships and invitations with the shared evaluator over rows, encrypted synced cache, invitation links; ADR 0034) and 11e (push wake-ups over FCM, hosted environment as Terraform on free allowances, Brevo email, migrate job, backups and alerts; ADR 0036 — the hosted apply and the on-device FCM and passkey checks await the owner's accounts) done |
| 12 | **Location Cloud + Realtime Circles** — real multi-device location sharing on server authority | ✅ Consent is a server row read by the shared evaluator; publishing only from the person's switch and their grants, validated and monotonic on the server; snapshot decided per member; WebSocket fan-out to entitled viewers (poll mode on request-billed hosting); freshness from capture; temporary sharing; "who can see me" from server truth; continuous sharing as a user-started foreground service with a persistent notification and no background permission; bounded trail with deletion; audit without coordinates; fused/platform provider behind one boundary with a hardware benchmark; proven end to end on the Xiaomi — ADRs 0037–0041 |
| 13 | **Production maps and places** — the map over Phase 12's truth, Places SDK (New), meaningful places | ✅ Everyone / per-circle scope with server-listed membership; people not drawn are listed with one reason, never a coordinate; a lost connection dates the picture instead of erasing it; a camera policy that never overrides a person exploring; Cirava's own markers; place search behind the existing cost policy with one restricted key, a four-field mask and session tokens; Home / School / Work (one each) and custom places, provider-sourced places keeping only the confirmed minimum; every state verified without a key, tiles and real search pending the owner's key — ADR 0042. Deferred with reasons: synced/circle-shared places, geocoding, profiles |
| 14 | **Navigation + Trips / ETA** — real routes, real turn-by-turn, live journeys and per-trip consent | ✅ The decision resolved on a measured fact: the Routes API supports IP restrictions only, so routing is a **backend** capability (`/v1/routes:plan`, server-side key, cached, rate-limited) and guidance a **device** one (Navigation SDK 7.9.0, which replaced `play-services-maps` in place without rewriting Cirava's map layer). The flow `Place → Destination → Route → Trip → progress → ETA → arrival` is pure and shared; the trip runs on the Phase 12 engine as the named demand `"trip"` — no second location service, driving model or realtime stack; no route is ever bought on a GPS fix (a sustained deviation, a lapsed cooldown, a per-trip budget); the ETA carries where it came from and arrival is a policy with hysteresis, so driving *past* a destination does not arrive. Sharing is consent **per trip**: a location grant never unlocks a trip and a trip grant never unlocks a location, the rule itself checks the trip id, revocation takes effect on the next read, and the server stores a label, a state and an ETA with **no coordinate, polyline or history** — a finished trip is dropped after an hour — ADR 0043. Deferred with reasons: journey history, multi-stop, offline routing; trip *monitoring* with escalation stays in Phase 16 |
| 15 | **Events + Family Planner** — events, RSVP, reminders, recurrence, calendar, tasks, shopping, announcements | ✅ Built on Cirava's own objects, not a third-party calendar: a gathering is one row with a typed recurrence expanded on read (monthly dates computed from the seed, so a 31st does not clamp to the 28th and stay there), a `TimeWindow` that keeps the zone it was scheduled in, and circle-wide or invite-only visibility where a gathering you may not see reads as **absent** rather than forbidden. Answering an invitation and being seen on the way are two decisions with two controls: `GatheringShareGrant` is one person, one circle, **one gathering**, revocable, expiring with the occasion — the fourth grant of the same shape as location, driving and trips, and none of them substitutes for another. Five arrival states keep "not sharing" (a choice), "no recent update" (a gap) and "not set off yet" (ordinary) distinct, and **nothing computes or displays "late"**. Getting there hands the venue to the Phase 14 trip flow — no second trip, no second destination model, no route in the planner — named after the *venue* rather than the gathering, and linked to it only where the consent exists. Reminders are sent by the **server** on the existing five-minute pass, so a flat phone does not miss one and Cirava holds no alarm permission. Plus tasks, shopping, hand-typed birthdays (no Contacts permission) and expiring announcements, an encrypted offline queue replayed by the device's own ids, and thirteen new actions through the one evaluator replayed against real rows — ADR 0044. Deferred with reasons: lateness in any form, Google Calendar as a dependency, materialised occurrences, device alarms, reminders for recurring gatherings |
| 16 | **Messaging sync + safety gateway** — cross-device messaging, server-authoritative order, the real safety boundary | ✅ The server becomes the authority for what was said, in what order and who may read it; the phone's encrypted store becomes a cache plus the queue of what it has not sent. The client's own message ids are kept and never replaced, and idempotency is a **database constraint** — a retry returns the message that already exists with the sequence it already had. Order is server-assigned per conversation under the row's own lock, and a device's clock is recorded but never used to sort. One append-only change log is the cursor's spine, so catching up is one indexed query whether a phone missed a frame or was off for a day — realtime is an optimisation and a frame is a **nudge** carrying a kind, a sequence and an id and never a body. `Delivered` comes only from a recipient device saying so; FCM acceptance and a published frame set nothing, and only a **new message** wakes a phone. The offline queue finally **drains itself** when a session returns — oldest first, never collapsing two messages into one, which is why messaging keeps its own queue rather than the planner's. Editing and deleting became the *rule's* decision rather than the caller's (`MessageResource` carries the sender), and every conversation, message and safety golden case is now replayed against real rows — all of them had been skipped, so no messaging or safety rule had ever been proven anywhere but the app. Safety gained a real server: an alert reaches the audience, an acknowledgement reaches the subject, and the **server** now notices a missed check-in that a flat phone could not — recording when it was *observed*, not when the deadline passed. Safety holds **no coordinate** anywhere and is never inserted into the conversation table. Cirava does **not** claim end-to-end encryption and says so in the contract — ADR 0045. Deferred with reasons: E2EE, media, voice and video, typing indicators, presence, public profiles, user search, autonomous escalation. Trip monitoring and emergency contacts move on |
| 17 | Driving 2.0 — passive trip detection (foreground service, ADR), trip history, evidence-based insights, crash workflow where honest | Built in part: driving mode, trips and evidence. No background driving or crash detection (decided against); state in docs/ops/launch-checklist.md |
| 18 | Automation / Smart Rules — trigger → conditions → authorization → action, server-evaluated | Built; state in docs/ops/launch-checklist.md |
| 19 | AI Assistant + Intelligence — permission-aware tool planner over authorized data only | Built; state in docs/ops/launch-checklist.md |
| 20 | Voice / Video / Advanced Connection — WebRTC, signalling, call state | Built; state in docs/ops/launch-checklist.md |
| 21 | Privacy, Data Controls, Compliance — location history (opt-in), privacy dashboard, export/deletion, consent records, policies, care mode considerations | Built; state in docs/ops/launch-checklist.md |
| 22 | Production Hardening, Scale, Play Store Readiness — load/chaos/DR drills, security review, accessibility, localization, staged rollout | Built; state in docs/ops/launch-checklist.md |
| 23 | Premium / Monetization — subscriptions that never paywall basic safety, Play Billing, server entitlements | Built; state in docs/ops/launch-checklist.md |

The full plan — inventory, corrections to the strategic brief, target architecture,
delivery model, non-functional standard, decisions — is `docs/ROADMAP.md`.

Before each phase, candidate features are scored on user value, safety value, trust
value, differentiation, technical complexity, privacy risk, battery impact, reliability
risk and maintenance cost. Highest total product value wins, not highest marketing
appeal.

---

## Circles: permanent and temporary

Cirava has two kinds of circle, and the creation flow forks on a single question:
**"Is this an ongoing relationship, or a specific occasion?"**

**Permanent circles** (Family, Household, Close Friends) persist. Membership is
long-lived, permissions are negotiated, and graduated autonomy applies over time.

**Temporary circles** (a trip, a wedding, a hike, a concert) carry an expiry from the
moment they are created. They:

- display a visible countdown everywhere they appear — a temporary circle that hides its
  countdown is a permanent circle in disguise, so the countdown is non-optional chrome;
- stop all sharing at expiry, automatically;
- notify members before expiry, with a one-tap extend;
- dissolve without anyone having to remember to clean up.

This matters because it removes the main reason people grant permanent access: needing
it once. Most real sharing needs are episodic, and the product should match that.

---

## Gatherings and the family planner (built in Phase 15 — ADR 0044)

A first-class product entity, not a variant of a Place or a chat message. Gatherings exist
because coordinating "come to this address, here's the pin, tell me when you arrive" currently
requires a messaging app plus a maps app plus guesswork — and because it turns the *always-on*
sharing model into *sharing exactly during this occasion*.

This section describes what was built. Where it differs from the original Phase 8 design sketch,
the differences are listed at the end with their reasons; the repository is the source of truth.

### Lifecycle

Stored lifecycle is `Scheduled | Cancelled`, and the *phase* a person sees —
`Upcoming | Happening | Finished | Cancelled` — is **derived from the clock** rather than stored.
A stored phase is a field that goes stale the moment nothing updates it; a derived one cannot
disagree with the calendar. A cancelled gathering is never "happening", whatever the time says.

### Entity concepts

- **Venue** — a saved place, a provider suggestion or a map pin, with the label the host chose.
  The source is recorded, and an ad-hoc venue does not pollute the user's saved places.
- **Time window** — a start, an optional end, and **the zone it was scheduled in**, kept so a
  reader in another zone is told rather than silently shown a different time. An open-ended
  gathering gets a three-hour grace before it counts as finished.
- **Recurrence** — a typed rule on one row (daily, weekly with weekdays, monthly, yearly; an
  interval; `until` or `count`), expanded on read, with exceptions for "just that one Tuesday".
- **Visibility** — the whole circle's, or invited-only. An invite-only gathering a person may
  not see is reported as **absent**, not as forbidden: "you are not allowed to see this" still
  tells them it exists.
- **Attendees** — invitees with an **RSVP** (Going / Maybe / Can't) and a **separate** choice
  about being seen on the way. Answering and being followed are two decisions with two controls.
- **Arrival share** — `GatheringShareGrant`: one person, one circle, **one gathering**,
  revocable, and expiring with the occasion by default (its end plus half an hour). Being at the
  same gathering is not consent to be watched approaching it, and a grant for one gathering
  opens no other.
- **Arrival** — five states, kept distinct because the distinctions are the product:
  *not set off yet*, *on the way* (with an ETA), *arrived*, *not sharing their journey* (a
  choice, and a complete answer), and *no recent update* (a gap in knowledge, not a decision).

### Flow

1. **Create** — the host sets a title, a time window, an optional venue, a guest list, and
   whether the gathering is the circle's or invite-only.
2. **Invite** — invitees get **one** notification carrying an identifier and no content: no
   title, no venue, no coordinate appears in a notification.
3. **Gathering screen** — when it is, where it is, who is coming, and — only for the people who
   agreed to it — whether they are on their way and roughly when.
4. **Navigate** — hands the venue to Cirava's own trip flow (Phase 14): a real route, a real
   ETA, and real turn-by-turn. The screen plans nothing itself and **starts nothing** — the
   person presses Start on the trip surface.
5. **"Let them see you on the way"** — a switch of its own, off until turned on, expiring with
   the occasion. Only with it on is the journey linked to the gathering at all.
6. **Arrive** — the trip completing at the venue is what "arrived" means. Nobody is told
   anything by a gathering that the arriving person did not agree to.
7. **Called off** — a cancelled gathering stops being somewhere to navigate to, its shares end,
   and the row is dropped after its retention window.

### The rest of the planner

Tasks (a title, an optional assignment, three states), shopping lists, birthdays and
announcements. Deliberately small, and deliberately one notification category with one
preference rather than four switches for one idea.

Birthdays are **typed in by hand**. Cirava does not ask for the Contacts permission to learn
four dates a year; reading somebody's entire address book for that is not a trade a family
should be offered.

Announcements expire, because a notice board nobody prunes is a notice board nobody reads. They
are distinct from chat and do not create a second messaging system.

### Cirava does not compute "late"

There is no lateness field, no lateness threshold and no lateness notification anywhere in the
product. A person whose whereabouts are unknown is not thereby failing, and software that nags
a family on incomplete data teaches them to distrust everything else it says.

### Why this fits the pillars

Every share the feature creates is bounded by an occasion that ends — the clearest case of
"sharing exactly during this occasion" rather than always-on. And it added no new provider, no
new credential, no second scheduler and no second location collector: the journey to a gathering
is the same trip machinery as any other journey, under the same consent discipline.

### Where this differs from the original Phase 8 sketch, and why

- **Arrival is not a geofence.** It is the state of the trip the traveller *declared* was to
  this gathering. A geofence would have been cheaper on battery but would also have meant
  detecting arrivals at a venue for people who never agreed to be detected, and inferring a
  journey Cirava was not told about. Geofence-based arrival remains sequenced for Phase 16
  alongside check-ins, where background location has its own ADR.
- **Navigation is Cirava's own, not a handoff to another app.** Phase 14 built real routing and
  real guidance, so there is nothing to hand off to and no duplication in using it.
- **There is no host "announce arrivals" policy.** Each attendee's own grant decides who sees
  them, which is a stronger rule than a host-level switch and needs no second mechanism.
- **No temporary circle is created per gathering.** The gathering's own grant is the bounded
  thing; a whole circle per occasion would be more machinery for the same guarantee.
- **Inviting people who do not use Cirava is still not built.** It needs a scoped, expiring,
  revocable link and a security review, as the original sketch said.

---

## What Cirava will not do

- No covert or hidden tracking mode, in any tier, role or configuration.
- No sale of user location or personal data, including "aggregated" audience segments.
- No claimed emergency-services capability that is not actually implemented.
- No engagement mechanics that manufacture anxiety to drive usage.
- No paywalling of safety-critical functionality.

## Proposed, not settled

The following are **proposed policy** and are not final until the security, privacy and
data architecture is designed:

- automatic deletion of live location traces on gathering or temporary-circle expiry;
- retention windows for location history and for the view audit log;
- what "delete my data" guarantees end to end, including backups and derived data;
- export format and scope.

These are recorded here so they are not quietly forgotten, and are explicitly not
commitments yet.
