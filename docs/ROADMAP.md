# Cirava — Master Product & Production Architecture Roadmap

**Status:** ADOPTED 2026-09-18 — decisions D1–D6 taken (§6); Phases 11–16 done; Phase 17 built and not closed — four gates outstanding (docs/plans/phase-17-plan.md §17-18)
**Date:** 2026-09-18 (status line updated 2026-09-26)
**Supersedes:** the 12-phase list in `PRODUCT.md` (rows 11–13 there are replaced by §5)

---

## 1. Where Cirava actually is

Ten phases, sixteen commits, ~32 500 lines of Kotlin in one Android module. Every
phase was built to the same standard: pure domain, one permission evaluator, encrypted
fail-closed local records, honest UI states, three consecutive green device runs. The
result is a **complete single-phone product foundation with every remote boundary
drawn and deliberately left empty.**

### 1.1 Inventory — built, on one phone

| Area | What exists | Remote boundary (interface only, unbound) |
|---|---|---|
| Identity (Phase 3a) | Session model, Keystore credential store, session gate, onboarding, sign-out; `beginSignIn` answers `NoBackend` | — (`IdentityRepository` needs a backend to do anything) |
| Circles (Phase 4) | Circles, membership state machine, roles, invitations (unguessable, expiring, revocable tokens), one `PermissionEvaluator` | none yet — `LocalCircleRepository` is in-memory, process-lifetime |
| Location (Phase 5) | `LocationManager` engine behind `LocationHost`; Truth-in-Location (freshness, accuracy, source, mocked); foreground only; `LocationShareGrant` + `ViewLocation` | **no gateway declared yet** — nothing ever uploads or receives a position |
| Maps & Places (Phase 6) | maps-compose behind one adapter, truthful own marker, grant-gated member markers (no producer), private encrypted places | tiles need a restricted key; Places SDK deferred |
| Notifications (Phase 7) | Typed events, pure policy, 4 channels, privacy templates, re-authorized deep links | `RemotePushDelivery` — bound to FCM in 11e (ADR 0036) |
| Safety (Phase 8) | Check-in/journey sessions, missed-check-in and help alerts, safety channel, deadlines evaluated (no alarms) | `SafetySyncGateway` |
| Driving (Phase 9) | User-started sessions, explainable evidence policy, permission-free interaction counts, circle-scoped share grants, summary-only retention | `DrivingSyncGateway` |
| Messaging (Phase 10) | Circle + direct conversations on the evaluator, join-forward history, encrypted per-conversation store, offline-first sends that honestly wait, reactions/edit/delete/receipts/drafts/labels | `MessagingSyncGateway`, `RemoteMessagingDelivery` |

> §1 is the inventory **as adopted on 2026-09-18** and is kept as the historical baseline the
> plan was made against. For what exists now, read the per-phase sections below: Phases 11–15
> are marked DONE with what each delivered and what it deliberately did not.

Cross-cutting facts that matter for what comes next:

- **The domain is already portable.** `domain/` has 74 files and imports nothing from
  `android.*` or `androidx.*`. Fifteen files carry `javax.inject` annotations. It can
  become a shared Kotlin module compiled for the JVM backend with no rewrite.
- **The manifest asks for three permissions** (fine/coarse location, notifications).
  No background location, no foreground service, no alarms, no accessibility service.
  Every later phase that needs more must justify it in an ADR.
- **Dependencies are minimal**: Compose, Navigation, Hilt, coroutines, maps-compose.
  No Room, Retrofit, Firebase, Play Services location, WorkManager.

### 1.2 Not built — the honest list

Production backend and accounts; cloud sync of anything; real-time location between
people; production Maps/Places/Geocoding/Routes; in-app navigation; events and the
Family Planner (calendar, tasks, shopping, reminders, announcements, schedules);
remote SOS delivery, trip monitoring, emergency contacts; passive trip detection,
route/distance, crash workflows; geofences; location history; battery status;
automation engine; AI assistant; voice/video; data export/deletion/privacy dashboard;
billing; crash/ANR/performance monitoring; Play Store listing and compliance.

### 1.3 Corrections and nuances to the strategic brief

These change decisions, so they are stated up front.

1. **Navigation SDK.** It bundles its own map view (`com.google.android.libraries.
   navigation`) and *replaces* the Maps SDK dependency — correct. Two further facts:
   it is available only under a Google Maps Platform agreement with Navigation SDK
   access enabled on the project, and it adds tens of megabytes to the APK. The
   honest Phase 14 decision is therefore three-way: (a) embed Navigation SDK,
   (b) compute routes/ETA in-app (Routes API) and **hand off** guidance to the Google
   Maps app with the destination, (c) both, gated by access. (b) is where Cirava can
   start; it already gives "how far is Dad from dinner".
2. **Fused Location Provider** needs Google Play services. Xiaomi global ROMs have it;
   many devices in Cirava's likely markets do, some do not. The current
   `LocationManager` engine is the fallback, not dead code. The provider must be
   pluggable and *benchmarked* (battery, freshness, accuracy on the Xiaomi) before it
   becomes the primary — Phase 12, not now.
3. **Geofences**: the platform API (Play services) has the 100-per-user limit and
   latency the brief cites; it also needs `ACCESS_BACKGROUND_LOCATION` to fire when the
   app is not in the foreground. That single permission is the largest privacy and
   Play-policy decision left in the product. It is scheduled explicitly (Phase 12/16),
   never slipped in.
4. **"Million users" is a design target, not a launch-day load.** Design every service
   for horizontal scale (stateless API, Postgres with PostGIS, cache, pub/sub fan-out),
   launch in one region, and prove capacity with load tests before the beta widens.
5. **The client's evaluator becomes the server's evaluator.** The biggest risk in
   adding a backend is a *second* authorization model that drifts from the first. The
   plan below shares the Kotlin domain module between app and server so `PermissionEvaluator`
   is one function on both sides, with the server's answer final.

---

## 2. Target architecture

```
                                   CIRAVA PLATFORM
  ┌────────────────────────────────────────────────────────────────────────────┐
  │  Android app (Compose)            │  Later: iOS / web (same shared domain) │
  │  features/ → ViewModels → domain/ (shared Kotlin) → data/ (Keystore, sync) │
  └───────────────┬────────────────────────────────────────────────────────────┘
                  │ HTTPS (JSON)  +  WebSocket (realtime)  +  FCM (wake)
  ┌───────────────▼────────────────────────────────────────────────────────────┐
  │  API gateway: TLS, auth, rate limits, idempotency keys, request ids        │
  ├────────────────────────────────────────────────────────────────────────────┤
  │  Account │ Circle │ Location │ Messaging │ Safety │ Driving │ Planner/Events│
  │  (one Kotlin/Ktor service to start, modular by package; split when needed) │
  │  shared domain module: PermissionEvaluator, state machines, policies       │
  ├────────────────────────────────────────────────────────────────────────────┤
  │  PostgreSQL + PostGIS │ Redis (cache, pub/sub) │ Object storage │ Outbox   │
  │  FCM │ Email/SMS providers │ Maps Platform (Places, Routes, Geocoding)     │
  │  Observability: OpenTelemetry traces/metrics/logs, crash + ANR reporting   │
  └────────────────────────────────────────────────────────────────────────────┘
```

Principles carried over unchanged: the server is the only authority; every decision
is re-made server-side with the shared evaluator; the view audit log is written by
the server and cannot be disabled; no covert mode; no sale of data; every remote
capability the app cannot verify is shown as "waiting" until acknowledged.

---

## 3. Repository and delivery model

- **Monorepo**: `app/` (Android), `shared/` (pure Kotlin: domain, codecs, policies —
  extracted from `app/src/main/java/com/cirava/app/domain`), `backend/` (Ktor
  service, migrations, tests), `infra/` (IaC), `docs/`. One commit history keeps the
  client and server evaluator in lock-step.
- **Local stack**: `docker compose` with Postgres/PostGIS + Redis; the backend runs
  on the dev machine; the Xiaomi reaches it over the LAN for device tests. The hosted
  environment is `infra/cloud` (Phase 11e, ADR 0036).
- **Gates extended**: JVM tests (app + shared + backend), backend integration tests
  (Testcontainers), contract tests (the app's gateway clients against the real
  service), then the existing device gate (three consecutive green full runs) with a
  local backend bound. Same rules: authoritative test output only, no sleeps, no
  weakened tests, no secrets in the repo.
- **What the user must provision** (I cannot create accounts, accept terms or enter
  billing): Google Cloud project + billing (Maps Platform, FCM), Firebase project (FCM
  only, unless §6 chooses more), Play Console, an email provider (transactional), an
  SMS provider if phone OTP is chosen, a cloud account for hosting, a domain.
- **Free-first operating constraint.** Until the product earns, every environment
  runs on genuinely free tiers, chosen so that moving to paid capacity is a
  configuration change, not a rewrite: Docker Desktop (free for personal use) for the
  local stack; PostgreSQL/PostGIS and Redis in containers locally; for 11e a managed
  container runtime with an always-free allowance and HTTPS on its default hostname,
  a free-tier managed Postgres that supports the PostGIS extension, a free-tier hosted
  Redis, FCM (free), and a transactional email provider's free allowance. The exact
  services, each one's free-tier limits and the budget alerts are in
  `infra/cloud/README.md` (11e): Cloud Run, Neon, Upstash, FCM, Brevo. What is *not* free and is deferred:
  a custom domain (a few dollars a year; the passkey RP ID is chosen so the domain can
  be added later — see ADR 0033), Google Maps Platform beyond its monthly credit
  (Phase 13), SMS (Phase 22).

---

## 4. Non-functional standard for every phase from 11 on

| Concern | Requirement |
|---|---|
| Reliability | Idempotent writes (operation ids already exist for messaging; extend everywhere), retries with backoff on the client only for retryable failures, outbox pattern for server-side fan-out, graceful degradation to "waiting" states |
| Security | Server-side authorization on every request via the shared evaluator; short-lived access tokens + rotating refresh tokens bound to a device; device/session list with revocation; audit log; secrets in a manager, never in code; dependency and container scanning |
| Privacy | Data minimization per ADRs; retention per data class; export and deletion as first-class APIs; consent records; location history strictly opt-in; the undisableable view-audit log |
| Operations | OpenTelemetry from day one, structured logs without PII, crash/ANR reporting in the app, alerting on error budgets, blue/green or rolling deploys, forward-only migrations with rollback plans, backups with tested restores |
| Scale | Cursor pagination everywhere, geographic indexes (PostGIS), realtime fan-out through pub/sub, per-account and per-device rate limits, load tests before each beta expansion |
| Product truth | Every remote state has an honest local representation (waiting / failed / unknown) and copy; nothing is ever shown as delivered, arrived or safe without a server fact |

---

## 5. The roadmap

Phases 1–10 are the completed foundation. Each phase below lists scope, dependencies,
the decision(s) it must make, and what "done" means. Sub-phases are separate
milestone commits with the full gate each.

### Phase 11 — Production Backend + Account/Identity Platform (IN PROGRESS)

**Goal:** a real server, real accounts, real sessions, circles and membership living
on the server, and the app's identity/circle layers bound to it — with the evaluator
shared.

**Architecture (fixed for the phase):**

```
app/ (Android)  ──depends on──▶  shared/ (pure Kotlin/JVM: domain, PermissionEvaluator,
                                  policies, state machines, ids — no android.*, no IO)
backend/ (Ktor modular monolith) ──depends on──▶ shared/
  api/ (v1 routes, error envelope, idempotency, rate limits)   auth/ (WebAuthn RP, sessions)
  accounts/ devices/ sessions/ circles/ invitations/            authorization/ (context from DB → shared evaluator)
  persistence/ (PostgreSQL + PostGIS, Flyway migrations)        events/ (transactional outbox + dispatcher)
  notifications/ (FCM sender)                                   infrastructure/ (config, OpenTelemetry, health)
Redis: rate limits, challenges, cache, transient fan-out only. Postgres is the only authority.
Contracts: explicit versioned DTOs (`/v1`), never domain objects on the wire.
Server authority: ids, timestamps (UTC), session validity, membership, invitations, every decision.
```

The client keeps its local, encrypted, fail-closed stores as caches with explicit
offline/stale states; nothing local is ever shown as server-confirmed without an
acknowledgement.

| Sub-phase | Scope | Done when |
|---|---|---|
| 11a Shared domain — **DONE** (ADR 0031) | Extract `domain/` into `shared/` (pure Kotlin JVM module); the app depends on it; no behaviour change | All 453 JVM tests pass from the new module layout; device suite green |
| 11b Backend skeleton — **DONE** (ADR 0032, 0035) | `backend/` Ktor service, PostgreSQL/PostGIS via Flyway migrations, Redis, OpenTelemetry, health checks, docker compose, request ids, structured logging, rate limiting, idempotency keys, transactional outbox, least-privilege roles, fail-closed config | 49 backend integration tests green against Testcontainers; `docker compose up` + the backend answer `/health/ready` locally and from the Xiaomi over the LAN; Jaeger shows redacted traces |
| 11c Account service — **DONE** (ADR 0033) | Verified-email bootstrap and sign-in, **passkeys** (WebAuthn relying party on webauthn4j; Credential Manager on Android — on-device ceremony needs the 11e HTTPS host and asset links), Google as an unimplemented optional boundary, device-bound sessions (15 min access + 30 d rotating refresh, reuse detection), device list, per-device and everywhere-else revocation, recovery by verified email, deletion with a 7-day grace, rate limits, lock state, audit trail; Android: backend repository with one refresh coordinator, Keystore codec v2, sign-in and account screens | 72 backend integration tests (incl. real WebAuthn ceremonies); app JVM 247; `BackendIdentityDeviceTest` signs the Xiaomi into the LAN backend with a real code, stores under the Keystore, lists devices, signs out, deletes and revives; full device suite OK(109) ×3 |
| 11d Circles on the server — **DONE** (ADR 0034) | `/v1/circles` + `/v1/invitations` on the shared evaluator over rows (`CircleAuthority`), server `joinedAt`, one-owner index, transactional owner transfer / leave / remove / dissolve, single-use bearer links won by exactly one redeemer, per-actor idempotency, outbox events; Android: `CachedCircleRepository` (Keystore-encrypted, sync state shown), `CircleSync` (session + foreground pull, server history → local events once), `BackendCircleCommands` / `LocalCircleCommands`, join screen + `cirava://join` links + share sheet | Backend 80 (golden parity from DB rows, 3-account flows, concurrent accept race); app JVM 260; `CircleBackendDeviceTest` runs two full client stacks on the Xiaomi through the LAN backend (create → link → join → confirm → leave → dissolve); full device suite OK(110) ×3 |
| 11e Push + deploy — **DONE in code** (ADR 0036); hosted apply, real FCM delivery and the on-device passkey ceremony await the owner's accounts | `push_tokens` per session (V004), `PUT/DELETE /v1/push/token`, `PushFanOut` outbox sink → identifiers-only data messages to every phone a circle event concerns (dead tokens forgotten, platform outages retried then dead-lettered with an alert), `FcmPushSender` over the HTTP v1 API with the JDK's own service-account JWT, after-commit outbox nudge with inline dispatch for request-billed CPU, Brevo email provider, `backend migrate`; Android: `PushGateway` (register per session and token rotation with backoff, honest `PushState` on the account screen), `CiravaMessagingService` (fetch within the platform's budget), Firebase initialised by hand from `local.properties` — no plugin, no JSON, no analytics; `infra/cloud`: Terraform for Cloud Run + Neon + Upstash + Secret Manager + alerts + budget, Dockerfile, migrate job, backup script | Backend 97 (push flows incl. fan-out targets, dead token, retry, sign-out silence; FCM sender against a scripted Google with a verified RS256 assertion; Brevo; nudge/inline/kick); app JVM 266; `PushDeviceTest` on the Xiaomi: a confirmation on one phone wakes the other through the LAN backend's recorded wake-up, fed through the real parser and gateway; `terraform validate` against real provider schemas; full device suite ×3 |

| Phase 11 close-out — **DONE** | Load baseline (`:backend:loadBaseline`, 50 virtual users, read-heavy mix, zero failures, numbers in `docs/ops/load-baseline.md`); restore drill (dump → fresh database → `migrate` reports nothing to do); security review with four findings fixed (`docs/security/phase-11-review.md`) | Penetration test and CVE sweep deferred to Phase 22 |

**Not in 11:** location upload, messaging sync (12/15), Places/Routes (13).

### Phase 12 — Location Cloud + Realtime Circles — DONE (ADRs 0037–0041)

Delivered: V005 (`location_grants` as the server's consent, `latest_locations` upserted
under the monotonic rule, a bounded `location_history`, per-device publication cursors,
`location_audit` without coordinates); `LocationService` (grant/revoke/expire, validated
publish with per-point reasons, snapshot decided per member by the shared evaluator,
retention, deletion) and `RealtimeHub` (WebSocket `/v1/realtime`, token in the first
frame, server-validated subscriptions, per-recipient fan-out, Redis pub/sub bridge);
`/v1/location/*`, `/v1/circles/{id}/locations` with `ETag`, `/v1/circles/{id}/location-grants`;
`CIRAVA_REALTIME_MODE` (`websocket` locally, `poll` on request-billed Cloud Run). Android:
`FusedLocationDataSource` + `LocationProviderSelector` behind the existing
`LocationDataSource` (Xiaomi benchmark in `docs/ops/location-provider-benchmark.md`),
`RemoteLocationUploadPolicy` and `LocationPowerPolicy` (shared, tested invariants),
`LocationCloudService` (publishing and viewing loops), `RemoteLocationRepository`
(encrypted, account-scoped cache and the map's `MemberLocationSource`),
`ContinuousSharingService` (user-started location foreground service, no
`ACCESS_BACKGROUND_LOCATION`), the sharing card (switches, who can see me, temporary
sharing, stop). Proven on hardware: `LocationCloudDeviceTest` (real provider → real
backend → real WebSocket → the authorised phone; a member without a grant excluded;
revocation drops the marker before the next point). Load: `:backend:locationLoadBaseline`.
**Owner-run still owed:** outdoor/driving benchmark, battery per hour of continuous
sharing, the Play foreground-service declaration before any Play release.
Location history UI remains Phase 21; battery upload deferred until a feature needs it.

### Phase 13 — Production maps and places — DONE (ADR 0042)

The map over Phase 12's truth: scope (everyone / one circle, server-listed membership),
people not drawn listed with one reason, a lost connection dating the picture, a tested
camera policy (`MapCameraPolicy`), Cirava's own markers (`MarkerComposable`), loading and
slow states, "what this device publishes" on the map. Places SDK for Android (New) 5.3.0
behind the Phase 6 contract (`GooglePlacesDataSource`: four-field mask, session tokens,
offline short-circuit, cancellation, classified errors, Google attribution) with the same
restricted key as Maps, bound only when the key exists. Meaningful places: `PlaceKind`
(Home / School / Work singular per owner, Custom), record layout 2 reading layout 1,
provider-sourced places keeping the confirmed minimum. Search screen and kinds on
list/detail. No backend change. **Owner-run still owed:** the restricted key (Maps SDK
+ Places API (New), Android restriction, budget and quotas) and, with it, the keyed
hardware validation (tiles, canvas markers, camera, real suggestions). **Deferred with
reasons** (`docs/plans/phase-13-plan.md`): synced / circle-shared places (needs a
grant-shaped consent, server storage, audit), geocoding / reverse geocoding, profiles and
display names, a server-side Places proxy (escalation only), event places.

### Phase 14 — Navigation + Trips / ETA — DONE (ADR 0043)

The three-way decision in §1 resolved to **(c) both**, and the reason was a measured
fact rather than a preference: Google's Routes API supports **IP restrictions only**, so
an Android application restriction does not apply and a routing key inside an APK is an
unrestricted key in every user's pocket. Routing therefore became a backend capability
(`POST /v1/routes:plan`, `CIRAVA_ROUTES_API_KEY` server-side, cached and rate-limited),
and guidance a device one (**Navigation SDK 7.9.0**, served by the existing
Android-restricted key). The Navigation SDK replaced `play-services-maps` in place — it
bundles `com.google.android.gms.maps.*` itself — and Cirava's map layer was not rewritten.

Delivered: the domain flow `Place → Destination → Route → Trip → progress → ETA →
arrival`, all pure and in `shared`; route preview and a real polyline overlay on the
existing map with a `FitRoute` camera mode; destination selection from a saved place, a
provider place, a map point or a member; trip start/stop over the **Phase 12** engine as
the named demand `"trip"` (no second service); live progress measured along the route; an
ETA carrying its `EtaSource`; arrival by `ArrivalPolicy` with hysteresis; a `ReroutePolicy`
that buys a route only for a sustained deviation past a cooldown within a budget; real
turn-by-turn through `GoogleNavigationBoundary` with `NavigationView` and an explicit
lifecycle; per-trip consent (`TripShareGrant`, `Action.ViewTrip`,
`Resource.TripResource`) enforced by the shared evaluator and replayed by the backend
against its own rows; trips and shares in V006 holding **a label, a state and an ETA and
no geometry**; realtime `trip`/`tripEnded` over the existing hub; immediate revocation.

Deliberately not built: journey history (a trip is dropped an hour after it ends),
multi-stop trips, offline routing, and ETA sharing outside a circle. Trip *monitoring*
with deviation escalation remains Phase 16, where it belongs with SOS.

### Phase 15 — Events + Family Planner — DONE (ADR 0044)

Built on Cirava's own objects rather than a third-party calendar, and deliberately so: a
family whose plans live in Cirava must be able to use it with no other account involved.
Importing from Google Calendar stays possible later precisely because the gathering is not a
projection of somebody else's row.

Delivered: `Gathering` with a `TimeWindow` that keeps the zone it was scheduled in, an optional
`Venue`, circle-wide or invite-only visibility, and a derived `GatheringPhase`; recurrence as
**one row and a typed rule expanded on read**, with per-occurrence exceptions and monthly dates
computed from the seed so a 31st does not clamp to the 28th and stay there; `Rsvp` and the
arrival share as two separate decisions with two separate controls; `GatheringShareGrant` —
one person, one circle, **one gathering**, revocable, expiring with the occasion — as the
fourth grant of the same shape as 0012, 0025 and 0043; five arrival states where `NotSharing`
(a choice), `Unavailable` (a gap) and `NotStarted` (ordinary) stay distinct; the event → place →
navigation handoff into the **Phase 14** trip flow with no second trip, no second destination
model and no route computed in the planner; arrival joined to the trip the traveller *declared*
was to that gathering (`trips.gathering_id`, V009), never matched by coordinate or label;
server-sent reminders on the existing five-minute maintenance pass with a claim marker so two
instances cannot remind anybody twice (V008); tasks, shopping lists, hand-typed birthdays and
expiring announcements; one `EventCategory.Planner` with one preference; realtime planner
frames carrying **ids and a kind, never content**, over the Phase 12 hub; an encrypted,
collapsing, bounded offline queue replayed against the device's own ids; and thirteen new
actions through the one `PermissionEvaluator`, replayed by the backend against real rows.

Deliberately not built, each for a reason: **lateness** in any form — no field, no threshold,
no notification, because there is no honest version of it on incomplete data; Google Calendar
account integration as a dependency; Contacts access for birthdays; materialised occurrence
rows; device alarms for reminders; and reminders for recurring gatherings, which need
per-occurrence state and are excluded by V008's index rather than pretended at.

**Carried forward, not done:** messaging sync. This phase's original scope included binding
`MessagingSyncGateway` / `RemoteMessagingDelivery` on the grounds that events and conversations
share a fan-out path. They do, but the planner's own fan-out was built on the existing outbox
and hub without needing it, and messaging sync needs its own server-side conversation and
message storage — a phase's worth of work, not a checkpoint's. `MessagingModule` still binds
both as empty optionals and every send still reads "Waiting to send" (ADR 0030). It moves to
Phase 16, where the safety gateway is bound alongside it.

### Phase 16 — Messaging sync + safety gateway — DONE (ADR 0045)

Phase 10 built messaging for one phone and left the whole server boundary written down and unbound:
`MessagingSyncGateway` with send/pull/acknowledge, the `RemoteChange` vocabulary, an opaque sync
cursor, `serverSequence` on the message, and a `DeliveryState` whose own doc says `Sent` and
`Delivered` are *"only ever set from a real acknowledgement"*. Phase 8 did the same for safety. So this
phase is the server side and the bindings, not a redesign — the audit found only five places where the
existing shape genuinely did not reach.

Delivered: server conversations, membership, messages, reactions and acknowledgements (V011), with
idempotency as a **constraint** (`UNIQUE (conversation, client_message_id)`) so a retry after a lost
response returns the message that already exists; server-assigned order per conversation under the
row's own lock, with the sender's clock recorded and never used to sort; **one append-only change log**
as the cursor's spine, holding references rather than content, so catching a device up is one indexed
query whether it missed a frame or was off for a day; a cursor-paged sync endpoint and cursor-paged
history, because a numbered page shifts under a scrolling reader; `DeliveryTransitions` making the
delivery promises structural — nothing reaches `Sent` except from an unsent state, `Delivered` only
from `Sent`, neither goes backwards; realtime delivered **by account** rather than by circle
subscription, which is the one place the existing architecture could not reach because a direct
conversation has no circle; a frame that is a **nudge** (kind, sequence, id — never a body) triggering
a pull from the stored cursor, so one path brings a message into a phone; FCM waking a phone for a new
message and nothing else; the offline queue **draining itself** when a session returns, oldest first
and never collapsing two sends; `Resource.MessageResource` making ownership the rule's answer rather
than the caller's; and a real safety server — an alert reaching the audience, an acknowledgement
reaching the subject, and the **server** noticing a missed check-in that a flat phone could not.

Two guards that had been quietly excluded are now earned. Every conversation and message golden case
replays against real rows (`ConversationAuthorityParityTest`), and so does every safety case — all of
them had been skipped, honestly but for four phases, which meant no messaging or safety rule had ever
been proven anywhere but the app. The safety skip turned out never to have been necessary.

Defects this phase surfaced, each invisible until something new looked at it: `DirectPairKey` joined
two ids with a literal **NUL**, which PostgreSQL cannot store in a text column; the first draft of V011
cascaded `conversations.created_by`, so deleting one person would have emptied a family's chat;
`circles.created_by` was `ON DELETE RESTRICT`, older than this phase, which made account deletion fail
for every real user; circle membership changes did not reconcile conversation membership until somebody
opened the conversation, so a rejoin kept its original join-forward boundary; and the first drain
filtered on `isOpen`, which excludes `Failed` — and a message typed with no network is precisely a
failed one, so it found nothing at all.

Two more, both found at the gate. The safety screens said "Cirava can't yet deliver them to anyone
else's phone" as a compile-time constant, which this phase turned into a lie; the caveat is now read
from the build. And fixing it renamed two banner titles that seven device tests pin, which took the
first hardware run to 8 failures — the titles went back rather than the tests being edited, because
the wording they replaced had not been wrong.

Verified on hardware and on a running system, not only in suites: 144 instrumented tests on the
Xiaomi, 0 failed; 50 two-account checks through the real server, Postgres, Redis and the realtime
socket; and both privacy audits clean with a sentinel proving they had something to find. TESTING.md
has the full record.

Deliberately not built, each for a reason: **end-to-end encryption**, and no claim of it — the contract
and SECURITY.md say plainly that the server can read message bodies because it has to in order to
store, order and deliver them; media of any kind; voice and video; typing indicators and presence;
disappearing-message cryptography; public profiles and user search; autonomous safety escalation and
emergency dispatch, which need their own product and legal review; and any second location collector,
realtime transport or notification pipeline.

**Carried forward:** trip monitoring with deviation escalation, emergency contacts and geofence-based
arrival — the rest of what was called Safety 2.0. These were to join Driving 2.0 in Phase 17; when
automation and passkey hardening took that slot they moved on to **Phase 18**, still wanting one ADR
between them because all three turn on background location.

### Phase 17 — Driving intelligence, smart automation and passkey hardening — BUILT, GATES OUTSTANDING

**Former Phases 17 and 18 combined**, and passkey hardening added, because passkeys do not work in the
real app. Audit and plan: `docs/plans/phase-17-plan.md`. Draft ADR: `docs/adr/0046`.

Combined for velocity and shared infrastructure — the five-minute maintenance pass, the outbox, the
realtime hub, the notification pipeline — and because an automation engine with no facts to consume is
not worth shipping. The subsystems stay uncoupled: activity produces facts and knows nothing about
rules, automation consumes facts and knows nothing about classifiers, identity touches neither.

What the audit found, and why the phase is smaller in one place and larger in two:

- **Automatic activity is already half-built.** `DrivingEvidencePolicy` has a passive read that takes
  no session and is already on screen. What is missing is walking and cycling, a transition model, and
  any way for activity to leave the phone. Pressing "Start driving" was never what made classification
  possible — it is the consent boundary for counting phone interactions (ADR 0026), so the control
  stays with its real purpose written down.
- **Gathering creation is unreachable.** The gateway, the ViewModel and the tests all exist and no
  screen calls any of them. The create form and the venue picker are the missing feature; the `Venue`
  model and `CreateGathering`'s `ActiveMembership` rule are already right.
- **Passkeys fail before the server is consulted.** The LAN backend serves `rp.id = "localhost"`,
  `/.well-known/assetlinks.json` answers 404, and the accepted origin is not this app's
  `android:apk-key-hash:…`. No app-side work can fix that: it needs an HTTPS relying-party host, which
  is owner-run. `infra/cloud/` already models it.


What the work then found, beyond the audit, and fixed rather than noted:

- **The automation engine had nothing feeding it.** Outside the tests, the only caller of `onFact`
  was the scheduled pass, so every reactive trigger was a rule that could be written, saved, shown as
  enabled, and never once fire. Closed with `AutomationFacts`/`FactBus` and real emitters for trips
  and gatherings (ADR 0046, decisions 55–58).
- **A rule's lead and ETA threshold were never compared.** `GatheringSoon(30 minutes)` matched on kind
  alone, so it fired on a fact emitted for a two-hour rule. Invisible for two checkpoints precisely
  because nothing emitted the fact. The threshold is now compared against the emitter's own
  measurement.
- **Seven of the thirteen triggers still cannot fire**, because they are observed on the phone and
  there is no ingest path for a device-observed fact. The builder no longer offers the three it used
  to, since a rule that looks like it is working is worse than one that is absent.



**Why it is not closed.** The code is built and every automated suite passes; four acceptance gates
are open, and three of them need hardware or a host rather than more code:

1. **Passkey hardware gate** — blocked on an HTTPS relying-party host. The backend's own diagnostic
   endpoint reports `rpIsUsable: false` with `RpIdNotAPublicHost`, `OriginNotHttps`, `NoAndroidOrigin`
   and `NoCertificateFingerprint`, and `/.well-known/assetlinks.json` correctly 404s because no
   signing certificate is configured. Owner-run; the exact variables and values are in the plan §17.
2. **Offline gate** — not run; needs the phone.
3. **Battery measurement** — not run; needs the phone, undisturbed, for long enough per condition to
   beat the one-percent resolution of its own battery readout.
4. **Five of the thirteen automation triggers are not implemented** — `EntersPlace`, `LeavesPlace`,
   `StartsDriving`, `StopsDriving` and `BecomesActivity`. The plan asked for them (§9.2 lists the
   place facts, §9.3 specifies device-side evaluation), so they are recorded as *missing* rather than
   deferred. What is absent is a consent-checked ingest endpoint for a device-observed fact plus the
   device half that produces one. None of the five is offered in the builder, so nothing in the
   product shows a control that cannot work.

The device half of the privacy audit is also unproven rather than clean, for the same reason as 2
and 3.

What the gate proved, and what it did not:

- **Device suite:** 163 instrumented tests on a Xiaomi 24117RN76G, `OK (163 tests)`, nothing failed.
- **Two-device automation gate:** 19/19 over HTTP with two real accounts — a rule runs while it is
  authorized, stops when the member leaves, and is visibly off rather than silently inert. It found
  three real defects on its first green run, all fixed.
- **Privacy audit:** the server half is clean; the **device half is NOT PROVEN**, because MIUI
  switched wireless debugging off after the suite and no logcat could be captured. The scan reports
  that as unproven rather than clean.
- **Not claimed:** the offline gate and the battery measurement, both of which need the phone. The
  passkey hardware gate stays owner-blocked on an HTTPS relying-party host.

Carried **out** of this phase and into Phase 18, so they are not lost: trip **monitoring** with
deviation and escalation, the emergency-contact model (people who may not be Cirava users), and
geofence-based arrival for check-ins — the rest of what was called Safety 2.0.

### Phase 18 — The rest of Safety 2.0

Trip monitoring with destination, ETA and deviation escalation; the emergency-contact model, including
people who are not Cirava users (SMS/call handoff, never a claim of contacting emergency services);
geofence-based arrival for check-ins. Carried here from Phase 17 when automation took its place, and
still wanting one ADR between them because all three turn on background location.

Automation itself moved **into** Phase 17.

**Recovery audit (2026-10-29):** 18-A…18-E are implemented — arrival ending a check-in (saved place or
shared trip), emergency contacts (management, verification, in-app reach; SMS awaits a provider), route
deviation on a watched journey (ADR 0047), and one safety automation action. "Raise or resolve a safety
state" was deliberately narrowed to **starting a check-in** (ADR 0048): a rule never raises an alert and
never resolves one. Device verification of trips and deviation waits on the Maps key; see
`docs/plans/cirava-recovery-and-completion-audit.md`.

### Phase 19 — AI Assistant + Intelligence

Intent understanding → permission-aware tool planner → Cirava tools (location, events,
places, safety, tasks) → authorization → truthful answer. The model never sees data
the requester could not see; every answer cites freshness; no invented facts.
Provider choice is a decision for that phase.

**Recovery audit (2026-10-29):** implemented as ADR 0049 — a server-side tool loop where seven tools call the
existing services as the person asking; facts reach the phone as cards from those services, not from the
model's text; the model never receives coordinates, account ids, messages or contact details; the one write
is a proposed task the person must confirm. Provider: Anthropic Claude via the official Java SDK, **off**
until the owner supplies a key and accepts the cost and data processing. No real provider call has been made.

### Phase 20 — Voice / Video / Advanced Connection

WebRTC media, signalling over the realtime gateway, call state and push, call
history, privacy (no recording without consent).

**Recovery audit (2026-10-30):** implemented as ADR 0050 — one-to-one audio and video calls in a direct
conversation, peer to peer and encrypted by the phones; four REST calls carry the two descriptions, frames
and pushes carry only "call X: ringing/answered/ended". No recording feature exists. Verified on the phone
against a browser peer on the same Wi-Fi in both directions, audio and video. A relay (TURN) is
configuration only until the owner provides one, so calls between networks are not yet possible.

### Phase 21 — Privacy, Data Controls, Compliance

Location history service (opt-in, retention, views, deletion, export), privacy
dashboard, data export/deletion end-to-end, consent records, privacy policy and
Play data-safety form, regional considerations (GDPR-style rights), family/children
policy review.

**Recovery audit (2026-10-30):** implemented as ADR 0051 — an inventory of every table enforced by a test,
a complete export (`GET /v1/account/export`), deletion proven by searching every column after the purge
(ten leaks found and fixed), outbox retention, and Privacy & data on the phone. Privacy policy, Play
data-safety answers and the children/families review are drafts for the owner and a lawyer; the age gate
they call for is the owner's decision and is not built.

### Phase 22 — Production Hardening, Scale, Play Store Readiness

Load tests to the target profile, chaos/failure drills, DR restore drill, security
review and penetration test, accessibility audit, localization pass, store listing,
staged rollout plan, on-call runbooks.

**Recovery audit (2026-10-30):** release builds fixed (no LAN address, no launch crash, owner-keyed signing,
an installable shrunk build that found and fixed a crash on every call); failure drills and a restore drill
run, each finding a defect that is now fixed (500s for outages, an unreadable restore); a crash lock on
retried writes fixed; load re-baselined on this machine (0 failures, no regression against the start of
the session); 12 screens pass automated accessibility checks; runbooks, rollout plan, Play readiness and a
listing draft written. Not done: penetration test, localization (strings are not in resources yet), a
person-led accessibility review, anything on hosted infrastructure.

### Phase 23 — Premium / Monetization

Subscription model that never paywalls basic safety (product principle), Play Billing,
entitlement service server-side, grace periods, family plans.

**Status (2026-10-30): implemented, not yet sold** — ADR 0052. Plus = the assistant and more than three
automations; safety is never gated. Server-side entitlements from Play-verified purchases, grace and
hold, family plans, real-time notifications. A real purchase awaits the owner's Play Console setup;
enforcement stays off until then.

---

## 6. Decisions — taken 2026-09-18

Approved: **D1 B, D2 A, D3 A, D4 A, D5 A, D6 A**, plus the shared-module strategy
recorded in ADR 0031 (Kotlin/JVM now, KMP-ready). The options are kept for the record.

**D1 — Backend stack**
- (A) Firebase-centric: Auth + Firestore + Cloud Functions + FCM. Fastest start; but
  the permission model would have to be re-expressed in security rules (a second,
  weaker evaluator), Firestore fits realtime location poorly at scale, and lock-in is
  total.
- (B) **Kotlin + Ktor service, PostgreSQL/PostGIS, Redis, FCM for push only** — the
  shared domain module gives one evaluator on both sides; PostGIS answers geofence and
  proximity questions; standard, portable, testable with Testcontainers. *Recommended.*
- (C) Supabase (Postgres + RLS + Realtime + Edge Functions): Postgres-native and
  quicker than B, but the evaluator would live in RLS/SQL rather than the shared
  Kotlin, and realtime fan-out at location volumes needs care.

**D2 — Identity**
- (A) **Own account service: passkeys as the primary credential (Android Credential
  Manager ↔ WebAuthn relying party on the server), account bootstrap by verified
  email (or phone, D3), Google sign-in as an optional IdP; Cirava issues its own
  sessions and never treats an IdP token as a session.** *Recommended* — matches the
  Phase 3 model already in the code and keeps the server the authority.
- (B) Firebase Auth as the identity provider (email link / phone OTP / Google), with
  Cirava sessions minted server-side after verifying the Firebase token. Faster;
  passkeys not native; partial lock-in.
- (C) Auth0 or similar hosted IdP. Fastest to passkeys; recurring cost per MAU.

**D3 — Account bootstrap channel**
- (A) **Email verification first** (transactional email provider), phone OTP added in
  Phase 22 when abuse controls and SMS budget exist. *Recommended for the beta.*
- (B) Phone OTP first (SMS provider, per-message cost, SIM-swap risk, strongest fit
  for family markets).
- (C) Both from day one.

**D4 — Hosting**
- (A) **Google Cloud** (same console as Maps Platform and FCM; Cloud SQL for
  Postgres, Memorystore, Cloud Run or GKE). *Recommended.*
- (B) AWS (RDS/ElastiCache/ECS) — equivalent, separate console.
- (C) A smaller provider (Hetzner/Fly) for the beta, migrate later — cheapest, more
  migration work.

**D5 — Repository layout**
- (A) **Monorepo with `shared/` Kotlin domain extracted from the app.** *Recommended.*
- (B) Separate backend repo, evaluator re-implemented and kept in sync by contract
  tests — drift risk.

**D6 — Roadmap adoption**
- (A) **Commit this document and update `PRODUCT.md` rows 11+ to §5** as a docs-only
  milestone, then start Phase 11a. *Recommended.*
- (B) Revise the roadmap first.

Deferred decisions, scheduled where they belong: FLP vs LocationManager primary
(12, after a benchmark); `ACCESS_BACKGROUND_LOCATION` and foreground services (12/16/17,
each with an ADR); Navigation SDK vs hand-off (14); AI provider (19); subscription
tiers (23).
