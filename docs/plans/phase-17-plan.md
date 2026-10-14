# Phase 17 — Driving intelligence, smart automation and passkey hardening

Audit and plan. No implementation code exists for this phase yet.

## 1. Repository state

`HEAD` is **`e456609`** — *"Phase 16 validation: the hardware run found eight, and both privacy audits
are clean"*. Working tree **clean**; no untracked files. The milestones the brief lists are all
ancestors, and `e456609` is two commits past the Phase 16 milestone `4bdd25a`.

Migrations run to **V013**, so this phase's first migration is V014.

## 2. The headline findings, before the detail

Four things decide the shape of this phase, and three of them are not what the brief assumes.

1. **Automatic activity is already half-built and nobody noticed.** `DrivingEvidencePolicy.assess`
   delegates to a private `assessPassive(window, now)` that takes **no session at all** and returns
   `Unknown / NotDriving / PossibleDriving / LikelyDriving` from evidence alone, with an elevated-run
   dwell (`likelyAfter = 60s`, `maxGap = 20s`). `DrivingHomeScreen` already renders it under "What
   Cirava can see right now" whether or not a session exists. What is missing is not automatic
   detection — it is **walking and cycling**, a transition model, and any way for the activity to
   leave the phone.
2. **"Start driving" has a legitimate purpose and must not be removed.** §5 asks the question and the
   audit answers it: a `DrivingSession` is what gates `InteractionSummary` — counts of app-opens and
   screen-ons *during a declared drive* (ADR 0026). Counting a person's phone interactions is a
   consented act, not something to start silently because their speed looks like driving. The session
   is also what a `DrivingShareGrant` scopes. So the control stays, reframed: automatic activity
   becomes the default reading, and the button becomes opt-in distraction awareness.
3. **Gathering creation is unreachable in the app.** `PlannerGateway.createGathering` →
   `BackendPlannerGateway` → `PlannerViewModel.createGathering` all exist and are tested; **no screen
   calls any of them.** There is no create-gathering route, no form, no venue picker. Phase 15 proved
   the server, the domain and a detail screen fed with injected state. So Checkpoint H is not
   integration work — it is the missing feature.
4. **Passkeys do not fail in the code. They fail because the relying party does not exist.** Detail in
   §7 below, but the short version: the LAN backend serves `rp.id = "localhost"`,
   `/.well-known/assetlinks.json` answers **404**, and the accepted origin is `http://localhost:8080`
   rather than this app's `android:apk-key-hash:…`. Credential Manager verifies the app↔RP
   association *before* the server is ever consulted, so `createCredential` cannot succeed. **This
   phase cannot prove passkeys on hardware until an HTTPS host exists, which is owner-run.**

Two smaller findings that belong here because they are cheap and real:

5. **Every passkey failure collapses into one message.** `PasskeyCeremonyRunner` catches
   `CreateCredentialException` / `GetCredentialException` wholesale and maps all of them to
   `AuthFailure.PasskeyUnavailable` → *"Passkeys aren't available on this device yet"*. No provider,
   no association, provider crash, server refusal and expired challenge are indistinguishable. This
   is precisely the message §22 forbids — and it is **why this has been hard to diagnose**.
6. **The whole five-minute maintenance pass is gated on the outbox being enabled.**
   `Application.kt` starts `accounts.startMaintenance(...)` inside `if (config.outbox.enabled)`. With
   the outbox off, expired WebAuthn challenges are never purged, planner reminders never send, safety
   never notices a missed check-in and messaging never prunes. Nothing today runs with it off, so this
   is latent rather than live; automation would be the fifth subsystem to inherit it.

## 3. Driving 1.0 — what exists

Entirely **device-local**. There is no `backend/.../driving` package at all, and no driving table in
any migration.

| Piece | Where | What it does |
|---|---|---|
| `DrivingSession` | `shared/…/domain/driving/DrivingSession.kt` | id, subject, `DrivingStartMode` (one value: `UserStarted`), `Active/Completed/Abandoned`, `EvidenceSummary`, `InteractionSummary` |
| `EvidenceSummary` | same | counts and a peak: `sampleCount`, `usableSampleCount`, `movingSeconds`, `peakMovement`. **No sample, no route, no position** — deliberate (ADR 0025) |
| `MovementLevel` / `MovementPolicy` | `DrivingEvidence.kt` | `Stationary / Low / Sustained / Elevated` at 0.5 / 3 / 8 m/s, every bound a constructor parameter |
| `DrivingEvidence` | same | one sample read as evidence: `capturedAt`, `accuracyMode`, `mocked`, `source`, `speedMps`, `level`, with freshness derived against `FreshnessPolicy` |
| `DrivingConfidence` | same | `Unknown / NotDriving / PossibleDriving / LikelyDriving / UserStarted` — the names *are* the certainty |
| `EvidenceReason` | same | eleven codes, rendered as sentences by `DrivingCopy`, logged as codes |
| `DrivingEvidencePolicy` | same | the deterministic read, including `assessPassive` with no session |
| `DrivingShareGrant` | `DrivingShareGrant.kt` | the grant-shaped consent chain's second link (0025) |
| `DrivingRetentionPolicy` | `DrivingRecord.kt` | 7 days, 20 sessions, on this phone |
| `KeystoreDrivingRepository` | `app/…/data/driving/` | `KeystoreRecordFile`, hand-rolled versioned codec |
| `AndroidDeviceInteractionSource` | same | the two interaction facts observable with no permission |
| UI | `features/driving/` | `DrivingHomeScreen`, `DrivingSettingsScreen`, `DrivingViewModel`, `DrivingHost`, `DrivingCopy` |

Permissions declared: `ACCESS_COARSE_LOCATION`, `ACCESS_FINE_LOCATION`, `POST_NOTIFICATIONS`,
`FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_LOCATION`, `INTERNET`. **No `ACTIVITY_RECOGNITION`.**
One location foreground service: `ContinuousSharingService`, `foregroundServiceType="location"`.

## 4. The exact automatic-activity gaps

1. **Taxonomy.** The vocabulary is driving-shaped. `MovementLevel` has no walking or cycling band and
   `DrivingConfidence` has no term for them. Walking and cycling are new.
2. **Transitions.** `DrivingEvidencePolicy` debounces one thing — the elevated run that promotes
   `PossibleDriving` to `LikelyDriving`. There is no transition model between five states, so nothing
   prevents the flapping §25 forbids once there are five to flap between.
3. **Publication.** Activity never leaves the phone. `LocationPointDto` carries `speedMps` but no
   activity; `MemberLocationDto` likewise. The map cannot render `● Live · Driving` for anyone else
   because no wire field exists.
4. **Facts.** Nothing emits a product-level fact. `EventCategory.Driving` exists in the notification
   domain, but no driving producer publishes a transition.
5. **Summaries and insights.** `EvidenceSummary` is per-session and device-local; there is no distance,
   no per-day rollup, no server row, and `DrivingRetentionPolicy` drops sessions after 7 days.

## 5. Trip and navigation — what exists, and is reused untouched

Phase 14 (ADR 0043): `NavigationDestination` with `DestinationSource` (`SavedPlace`, `ProviderPlace`,
`MapPoint`, `Event`), `Trip`, `TripShareGrant`, ETA, route progress, arrival, rerouting, the Routes
API behind a backend-only key, the Navigation SDK on the device, `trips.gathering_id` (V009).
`GatheringNavigation.destinationOf(gathering, linkToGathering)` already performs the
Gathering → Venue → `NavigationDestination` handoff, returns null when cancelled or venueless, and
takes its label from the **venue**, never the gathering title.

**Nothing in this phase adds to navigation.** No second route model, no second trip, no second ETA.
Activity is a parallel reading, not a trip.

## 6. Gathering and venue — what exists

`Venue(label, coordinate, address?, source: VenueSource)` in `shared/…/domain/planner/Gathering.kt`,
with `MAX_LABEL_LENGTH = 120`, `MAX_ADDRESS_LENGTH = 240`, `VenueSource ∈ {SavedPlace, ProviderPlace,
MapPoint}`, and a `toString` that prints the source and whether an address exists and **never the
label or the coordinate**.

**§10 is already satisfied in full**: compact, server-owned, no Google payload, no SDK type, not
logged. Nothing about the venue data model needs to change.

**§8 is already satisfied**: `PermissionEvaluator` grants `Action.CreateGathering` on
`Basis.ActiveMembership`, alongside `ViewPlanner`, `ViewAnnouncement`, `CreateAnnouncement` and
`ManageShoppingList`. `EditGathering` / `CancelGathering` remain the host's. No authorization change.

What is missing is the UI (finding 3). Reusable pieces already exist:
`GoogleMapAdapter` has `onMapLongClick → onLongPress(Coordinate)`; `PlaceSearchScreen` /
`PlaceSearchViewModel` / `GoogleAttribution` do Places search with attribution; `CalendarScreen` and
`GatheringDetailScreen` are the surfaces to enter from and land on.

## 7. Passkey diagnosis — complete, with the layer named

### What is correct

The server is a competent relying party. `PasskeyService` (backend, webauthn4j): 32-byte server
challenge in `webauthn_challenges` with a 5-minute TTL, `FOR UPDATE` + `consumed_at` **written before
any validation** so a replay cannot win a race, kind and account checked after the burn, ES256 +
RS256, `ResidentKeyRequirement.REQUIRED`, `UserVerificationRequirement.REQUIRED`, existing credentials
in `excludeCredentials`, a user handle that is the account UUID's 16 bytes and never the email,
`userHandle` compared against the stored account, sign count and `backedUp` updated from the
assertion, `Locked` refused, `PendingDeletion` cancelled on sign-in, credential-id uniqueness enforced,
rename/remove scoped by `account_id`, and `purgeExpiredChallenges` on the maintenance pass.
`backend/…/auth/PasskeyFlowTest.kt` passes as part of the green 211.

`V1Routes.assetLinks` serves the statement with both relations —
`delegate_permission/common.handle_all_urls` **and** `delegate_permission/common.get_login_creds` —
and **refuses to register the route at all** when no fingerprints are configured, so a misconfigured
deployment 404s rather than publishing a wrong statement. That is the right failure mode.

`infra/cloud/` already models the answer: Cloud Run for an HTTPS `*.run.app` host explicitly chosen as
*"HTTPS host for the passkey RP id and asset links without a domain"*, with `rp_id`,
`webauthn_origins` and `android_cert_sha256` as terraform variables.

The Android side has the affordances: `AuthEntryScreen` offers **"Use a passkey"**
(`testTag("auth.passkey")`) beside the email form, and `SessionScreen` lists passkeys, adds one
(`testTag("account.addPasskey")`) and removes one.

### What is broken — observed, not inferred

Probed against the running LAN backend on 2026-09-28:

```
POST /v1/auth/passkeys/register/options → 200
  {"rp":{"id":"localhost","name":"Cirava"},
   "authenticatorSelection":{"requireResidentKey":false,"residentKey":"required","userVerification":"required"},
   …}
POST /v1/auth/passkeys/authenticate/options → 200
  {"rpId":"localhost","allowCredentials":[],"userVerification":"required"}
GET  /.well-known/assetlinks.json → 404
```

**D1 — the relying party is `localhost`, and no HTTPS host exists. This is the root cause.**
`BackendConfig` defaults are `rpId = "localhost"`, `origins = ["http://localhost:8080"]`,
`androidCertSha256 = []`, and `infra/local/local.env` sets **none** of the three. Production config
*does* refuse these (`rpId == "localhost"` and any `http://` origin both throw
`ConfigurationException` outside Local), so the guard is right and simply never fires locally. For a
native app the caller origin is `android:apk-key-hash:<base64url sha256 of the signing certificate>`,
and the credential provider validates the app against `https://<rpId>/.well-known/assetlinks.json`
before minting anything. With `rpId = localhost` that fetch cannot resolve, so the ceremony fails
inside Credential Manager and the server never sees a request. **No amount of app-side work fixes
this.** The app points at `http://192.168.18.50:8080` (`local.properties`), which §17 correctly
forbids as a WebAuthn origin.

For the record, computed from `~/.android/debug.keystore`:

```
debug SHA-256   F7:C1:31:51:C3:2F:18:AD:5E:50:A1:5E:8D:15:6C:84:EA:6E:37:CF:88:02:5B:BC:59:74:A1:25:48:5E:A0:69
debug origin    android:apk-key-hash:98ExUcMvGK1eUKFejRVshOpuN8-IAlu8WXShJUheoGk
```

A certificate fingerprint is public by design — it is what `assetlinks.json` publishes. The keystore
is not, and is not in the repository.

**D2 — the options document contradicts itself.** webauthn4j emits `requireResidentKey: false`
alongside `residentKey: "required"`. The WebAuthn spec says the legacy boolean SHOULD be true when
`residentKey` is `required`, for Level-1 clients. Since `authenticate/options` sends
`allowCredentials: []`, a credential created as non-discoverable would be **unfindable at sign-in** —
which would look exactly like "passkeys don't work" even after D1 is fixed. Whether Android's
Credential Manager reads the legacy field is **to be verified, not assumed**; the fix is one line
either way and the test is cheap.

**D3 — one failure message for nine causes.** Finding 5 above. §22's list maps onto typed
`AuthFailure` values that do not exist yet: no provider, cancelled, screen-lock verification failed,
provider unavailable, **app association not configured**, rejected, challenge expired, credential
revoked, network. `CreateCredentialException`/`GetCredentialException` subclasses (including
`CreateCredentialProviderConfigurationException`, `CreatePublicKeyCredentialDomException` and the
`type` string on the base class) carry enough to distinguish most of them.

**D4 — no Credential Manager Signal API.** §21 and §55: a passkey removed server-side, or an account
deleted, leaves the credential in the provider forever. Nothing calls the signal API.

**D5 — no post-sign-in offer.** §75 wants *"Secure your Cirava account with a passkey"* after an email
sign-in. Enrolment lives only in the account screen.

**D6 — release signing is undefined.** `app/build.gradle.kts` has no release signing config, so
`assembleRelease` produces `app-release-unsigned.apk`. §19 cannot be satisfied for release until a
release certificate (or Play App Signing) exists — owner-run.

### Required owner-run authentication configuration

Nothing below can be done from this session; each needs an account, billing or a keystore.

1. **An HTTPS relying-party host.** Recommended: `cd infra/cloud/terraform && terraform apply` with
   the documented `terraform.tfvars`, which yields a `*.run.app` HTTPS origin. Needs a Google Cloud
   project with billing, plus Neon, Upstash, Firebase and Brevo per `infra/cloud/README.md`.
2. Set on that deployment: `CIRAVA_WEBAUTHN_RP_ID=<host>`,
   `CIRAVA_WEBAUTHN_ORIGINS=https://<host>,android:apk-key-hash:98ExUcMvGK1eUKFejRVshOpuN8-IAlu8WXShJUheoGk`,
   `CIRAVA_ANDROID_CERT_SHA256=<debug fingerprint>[,<release fingerprint>]`.
3. Point the phone build at it: `CIRAVA_BACKEND_BASE_URL=https://<host>` in `local.properties`.
4. Confirm `https://<host>/.well-known/assetlinks.json` is 200, valid JSON, no redirect.
5. For release: create or adopt a release signing certificate (or enrol in Play App Signing and take
   the fingerprint Google publishes) and add it to `CIRAVA_ANDROID_CERT_SHA256`.

Until 1–4 exist, the §58 hardware gate **cannot pass**, and this plan says so rather than discovering
it at Checkpoint I. Everything in Checkpoint B except the hardware gate is independent of it.

## 8. Automation — what exists

**Nothing.** One grep hit, in an unrelated test's prose. Every piece automation needs, however, is
already load-bearing elsewhere:

| Need | Existing thing |
|---|---|
| Scheduling | the five-minute `accounts.startMaintenance` pass in `Application.kt`, already shared by accounts, email codes, passkey challenges, idempotency, circles, location retention, planner reminders, safety and messaging upkeep |
| Durable dispatch | `OutboxWriter.append(tx, …)` + `OutboxDispatcher`, with inline dispatch for scale-to-zero |
| Realtime | `RealtimeHub`, including `publishMessaging`'s deliver-by-account path added in Phase 16 |
| Push | `PushFanOut` + `FcmPushSender`, target/deep-link vocabulary in `PushContracts` |
| Notifications | `CiravaEvent`, `EventCategory`, `EventPriority`, quiet hours, attention budget, dedup |
| Rate limiting | `RateLimitPolicy` + Redis (`rl:*` keys) |
| Idempotency | `IdempotencyStore` and the `Idempotency-Key` header |
| Authorization | the one shared `PermissionEvaluator` on rows via `CircleAuthority` |
| Offline queue | the Phase 16 messaging outbox pattern and `KeystoreRecordFile` |

There is **no Android `WorkManager` and no `CoroutineWorker` anywhere**. Device-side evaluation
therefore has no scheduler of its own; `ContinuousSharingService` is the only long-lived device
component, and it exists only while the person shares location.

## 9. Proposed architecture

Three subsystems, deliberately uncoupled (§1). Activity publishes facts; automation consumes facts;
identity touches neither.

### 9.1 Activity (new shared domain, beside driving — not replacing it)

`shared/…/domain/activity/Activity.kt`:

```
enum ActivityKind      { Stationary, Walking, Cycling, Driving, Unknown }
enum ActivityCertainty { Low, Medium, High }
data class ActivityReading(kind, certainty, observedAt, reasons: List<EvidenceReason>, speedMps?)
data class ActivityPolicy(bands…, dwell: Duration, maxGap: Duration)
data class ActivityTransition(from, to, at)
```

`ActivityPolicy.classify(evidence)` reads a single sample into a *candidate*;
`ActivityPolicy.advance(current, candidate, now)` applies hysteresis — a candidate becomes current
only after it has held for `dwell`, and a gap longer than `maxGap` invalidates the run and yields
`Unknown` rather than the stale answer. This is the existing `likelyAfter`/`maxGap` idea generalised
from one promotion to five states, and it is what answers §25.

Initial bands, marked **INITIAL POLICY DEFAULTS — SUBJECT TO VALIDATION** like `MovementPolicy`:
Stationary < 0.5, Walking < 2.5, Cycling < 7.0, Driving ≥ 7.0 m/s.

**Cycling can never be `High`.** A fast walk and a slow bicycle overlap, and so do a bicycle and
congested traffic; speed alone cannot separate them. `Cycling` is therefore capped at `Medium`, and
the cap is a documented consequence of not taking `ACTIVITY_RECOGNITION`, not an oversight.

**No new permission.** Evaluated and rejected: Google's Activity Recognition Transition API would
genuinely improve walking/cycling, and it needs the runtime `ACTIVITY_RECOGNITION` permission — a
dangerous-level permission exposing a continuous inference about the person's body, plus a Play
data-safety declaration. The existing location stream already carries speed, cadence and accuracy
under consent the person has already given for exactly this data. Promoting cycling to `High` is
deferred with its cost written down (§27).

**Where it runs:** on the publisher's device, inside `ContinuousSharingService`, from the samples it
already collects. The server cannot do better — it never sees the samples the phone discarded, and
deriving a new inference server-side from location would be a new use of that data. Two optional
fields go onto `LocationPointDto` (`activity`, `activityCertainty`) and onto `MemberLocationDto`, both
defaulted so older clients are unaffected.

**Visibility (§26):** the reader sees a member's activity if and only if the existing location grant
already lets them see that member's position. Activity is strictly less than a coordinate, so it needs
no new consent and gets no new grant — and a member who is not shared with sees no activity, not
`Unknown`.

### 9.2 Driving summaries and facts

Server: `driving_summaries` (V014) — one row per ended session or per automatic driving run, holding
`account_id`, `started_at`, `ended_at`, `duration_seconds`, `distance_meters`, `certainty`, optional
`trip_id`, and **no coordinate and no sample**. `DrivingRetentionPolicy`'s device-local 7 days is
unchanged; the server keeps summaries under their own stated retention.

Facts (`shared/…/domain/activity/ActivityFact.kt`): a stable product vocabulary —
`DrivingStarted`, `DrivingEnded`, `WalkingStarted`, `CyclingStarted`, `StationaryDetected`,
`TripStarted`, `TripApproaching`, `TripArrived`, `TripCompleted`, `GatheringStartingSoon`,
`GatheringCancelled`, `PlaceEntered`, `PlaceLeft`, `TimeReached` — each with a `factId` (stable, so
idempotency has something to key on), a `chainId` and a `depth` (§39). Classifier internals
(`EvidenceReason`, `MovementLevel`) are **not** facts (§28).

### 9.3 Automation

Shared domain, so app and server agree on both the rule and the sentence:

```
Automation(id, owner, scope: Personal|Circle(circleId), trigger, conditions, action,
           enabled, version, createdAt, updatedAt)
AutomationTrigger  — sealed: PlaceEntered/Left, DrivingStarted/Stopped, TripStarted/
                     EtaWithin/Arrived/Completed, GatheringStartingSoon/Cancelled/Begins,
                     AtTime(time, weekdays)
AutomationCondition — sealed, a bounded AND-list, no nesting: TimeWindow, Weekday, Member,
                     AtPlace, IsActivity, TripState, GatheringInvitee, BatteryBelow, Charging
AutomationAction   — sealed: Notify(target), Remind, CreateTask, Announce, SendMessage
AutomationSummary.of(rule): String
```

`AutomationSummary` lives in shared **because** §30 forbids showing internals and the server writes
notification text: one generator means the builder's preview and the notification cannot disagree.
Conditions are an AND-list with no nesting, per §32 — a rule the person cannot read is a rule they
cannot debug.

Server (V014): `automations`, `automation_versions` (a rule edited mid-flight must not change what an
in-flight execution was authorized for), `automation_executions` with
`UNIQUE (automation_id, version, fact_id)` as the idempotency **constraint** rather than a convention —
the same trick V011 used for messages — and `automation_cooldowns`. Indexes chosen from the access
paths in §49: `(circle_id, enabled, trigger_type)`, `(owner, enabled)`,
`(next_evaluation_at) WHERE enabled`, `(automation_id, created_at DESC)` for history. A fact selects
**candidates by trigger type and scope**; nothing scans the table.

Pipeline, each stage explicit (§37): fact → candidates → trigger match → conditions →
**authorization now** → idempotency → cooldown → action → execution record.

**Authorization at execution (§34) is the load-bearing rule.** At execution the engine rebuilds an
`AuthorizationContext` from current rows and asks `PermissionEvaluator` for **the action's own
action** — `ViewLocation` for a rule that would reveal a location, `SendMessage` for one that would
send, `CreateGathering` for one that would create — not merely `ExecuteAutomation`. A rule is a
standing *intent*, never a standing *grant*, and a revoked grant must make the execution fail
honestly and be recorded as denied.

**Execution placement (§35):** device for facts that never leave the device (battery, charging,
screen) and for `Personal` rules whose action is local; server for `Circle` rules, gathering and trip
triggers, and anything whose action touches another person. Place triggers are evaluated **on the
device that owns the place**, because saved places are device-local (the Phase 15 decision), and only
the resulting `PlaceEntered` fact — a place id and a time, never a coordinate — goes to the server.

**Scheduling (§36):** the existing five-minute pass. Time triggers and `next_evaluation_at` ride it.
No new timer, no Android loop. Finding 6's outbox coupling gets fixed or documented before automation
depends on it.

**Loop prevention (§39):** `chainId` + `depth ≤ 3` + per-rule cooldown + the idempotency constraint.
An action that produces a fact carries the chain forward; depth 4 is dropped and recorded.

### 9.4 Gathering creation and the venue picker

New: `CreateGatheringScreen` + `VenuePickerScreen` under `features/planner/`, reached from
`CalendarScreen` and `TodayScreen`, wired to the existing `PlannerHost.createGathering`. The picker
offers all three of §9's paths — Places search (reusing `PlaceSearchViewModel` and
`GoogleAttribution`), pick-on-map (reusing `GoogleMapAdapter.onMapLongClick`), and saved places —
each producing the corresponding `VenueSource`. No new venue model, no new navigation path: Navigate
already goes through `GatheringNavigation.destinationOf`.

## 10. Migrations

One migration, **V014**, or two if driving and automation land in different checkpoints (V014 driving,
V015 automation). Each gets constraints, ownership, the indexes above, deletion semantics, retention,
a restore check and tests, per the standing rule. Deletion semantics to decide explicitly (§54): an
automation whose **owner** is deleted is deleted; one whose **target** is deleted has that target
removed and is disabled if no target remains; one whose author leaves the circle is disabled rather
than silently retained — and `automations.created_by` will **not** be `ON DELETE CASCADE` or
`RESTRICT`, because Phase 16 found both of those bugs on `conversations` and `circles`.

## 11. Authorization actions

New, each with golden cases and replayed against real rows by the parity harness (§68 — and the
Phase 16 gate is the reason this is non-negotiable: every messaging and safety case had been skipped
for four phases):

```
ViewDrivingActivity     ViewDrivingSummary
CreateAutomation        EditAutomation      DeleteAutomation
ExecuteAutomation       ViewAutomationExecution
```

The gathering actions §68 lists already exist and already have golden cases. `ViewDrivingActivity` may
turn out to be unnecessary — if activity visibility is exactly the location grant's answer, the right
move is to reuse `ViewLocation` rather than add an action that duplicates it. Decided at Checkpoint C
from the code, not now.

## 12. Privacy implications

Driving plus automation is a routine detector: where someone works, when school ends, who is home when.
Constraints for this phase:

- **No coordinate in `driving_summaries`**, in a fact, in an automation rule, in an execution record
  or in any log — the same rule V012 held for safety, enforced by a test that reads the wire as text.
- **A place trigger travels as a place id**, never a coordinate, and the place stays device-local.
- **Automation rules are not logged.** A rule is a sentence about a family's habits.
- **Notification payloads carry a target and a deep link**, not the trigger's detail (§51).
- **Execution history is bounded** and scoped to people entitled to see it.
- **Activity visibility is the location grant's answer**, never circle membership (§26).
- `infra/local/privacy-audit-messaging.sh` gains the new tables, and its sentinel technique extends to
  automation rule text and driving summaries.

## 13. Checkpoint A scope — exactly this

1. This document. ✔
2. The complete passkey diagnosis, with the failing layer named and the owner-run blocker stated
   up front rather than discovered at the gate. ✔
3. The ADR draft (`docs/adr/0046`), covering §77's nineteen points.
4. **No implementation code.** The first code is Checkpoint B.

Checkpoint B is then scoped deliberately around the blocker: the typed failure taxonomy (D3), the
options-document fix with a test (D2), the Signal API integration (D4), the post-sign-in offer (D5), a
diagnostic that reports the RP configuration the app is actually talking to, and the server tests §65
lists — **all of which are provable without an HTTPS host** — with the hardware gate (§58) held open
and named as owner-blocked until the deployment exists.

## 14. Sequence

| Checkpoint | Contents |
|---|---|
| A | this audit, plan and ADR draft |
| B | passkey hardening: typed failures, options fix, Signal API, post-sign-in offer, diagnostics, tests. Hardware gate blocked on §7's owner-run list |
| C | activity domain: kinds, certainty, bands, transitions/hysteresis, facts, privacy rules, tests |
| D | activity on the wire + driving summaries server-side + UI + battery measurement + hardware validation |
| E | automation domain: trigger/condition/action, versioning, summary generator, authorization, idempotency, cooldown, loop protection, tests |
| F | automation server: persistence, candidate selection, scheduler on the existing pass, execution engine, outbox, realtime, FCM, rate limits, deletion |
| G | automation Android: builder, review, enable/disable, execution history, offline state |
| H | gathering creation + venue picker (the missing feature) and its automation triggers |
| I | full gate: suites, device, two-account, offline, revocation, privacy audit, battery, lint, R8, docs |

## 15. What this phase will not do

No second location service, driving engine, trip system, navigation engine, realtime transport,
notification manager or messaging system. No scripting language. No remote device control. No
emergency escalation. No AI driving or safety judgment. No E2EE claim. No custom passkey
cryptography. No `ACTIVITY_RECOGNITION` (§9.1). No weakening of any WebAuthn check to make LAN
development work — the answer to §57 is an HTTPS host, and it is on the owner-run list.

## 16. What Checkpoint H actually did, and the two defects it exposed

Written after the fact, because the brief asks the plan to stay the record of this phase.

**The missing feature, as planned.** `CreateGatheringScreen` and `VenuePickerScreen` under
`features/planner/`, reached from `CalendarScreen`, wired to the existing `PlannerHost.createGathering`.
The picker offers all three of §9's paths and produces the corresponding `VenueSource`. No new venue
model and no new navigation path. The draft lives in the view model rather than the screen, because
choosing a point on the map means leaving the create screen and coming back.

**"And its automation triggers" turned out to be the bigger half.** Wiring them found that the engine
had no production caller at all: outside the tests, the only thing that invoked `onFact` was the
five-minute pass. Every reactive trigger — a trip starting, a gathering cancelled — was a rule a
person could write, save, see listed as enabled, and never once have fire. Two defects came out of
that:

1. **No fact source.** Closed with `AutomationFacts` + `FactBus` (a late-bound seam, because a rule's
   action dispatches back through the planner) and real emitters: trip started, approaching, arrived
   and completed; gathering cancelled reactively, gathering starting-soon and began on the existing
   pass. Every emission happens after the transaction, and no emitter branches on what a rule did.
2. **Thresholds compared by kind alone.** `GatheringSoon`'s lead and `TripWithin`'s ETA were never
   checked, so a rule asking for thirty minutes' notice fired on a fact emitted for a two-hour rule.
   The function's own doc comment named this exact case. Now compared against
   `Observations.untilSubject`, the emitter's measurement at the moment of emitting, which is also
   what lets one scan serve every lead.

**What is still not possible, and is stated rather than approximated.** Seven of the thirteen triggers
are device-observed — driving start and stop, the three activity transitions, place entered and left —
and the server has no endpoint that accepts one. The builder no longer offers the three it used to,
because a rule that looks like it is working is worse than a capability that is visibly absent. A
recurring gathering's occurrences are not expanded for facts either; the scan matches the reminder
query's scope and says so.

## 17. The passkey hardware gate, measured at closeout

Still **blocked**, and this is the measurement rather than a restatement. Taken from the backend's own
diagnostic endpoint against the running LAN deployment, which computes these rather than asserting
them:

```
GET /v1/auth/passkeys/configuration
{"rpId":"localhost","rpName":"Cirava","rpIsUsable":false,"webOrigins":[],
 "androidOriginCount":0,"androidPackage":"com.cirava.app","certificateFingerprints":[],
 "assetLinksPublished":false,
 "problems":["RpIdNotAPublicHost","OriginNotHttps","NoAndroidOrigin","NoCertificateFingerprint"]}

GET /.well-known/assetlinks.json  ->  404
```

The 404 is correct behaviour, not a second fault: `Route.assetLinks` returns without registering the
route when no signing certificate is configured, so a misconfigured deployment serves nothing rather
than an empty or wrong statement.

### The exact remaining external dependency

One thing, with four consequences. **An HTTPS host for the backend** — a public DNS name with a
valid certificate. Everything else is configuration that follows from it:

| What | Variable | Needed value |
|---|---|---|
| Relying-party id | `CIRAVA_WEBAUTHN_RP_ID` | the HTTPS host, bare — no scheme, no port |
| Accepted origins | `CIRAVA_WEBAUTHN_ORIGINS` | `android:apk-key-hash:98ExUcMvGK1eUKFejRVshOpuN8-IAlu8WXShJUheoGk` for this machine's debug key, plus `https://<host>` if a web client is ever added |
| Asset links | `CIRAVA_ANDROID_CERT_SHA256` | `F7:C1:31:51:C3:2F:18:AD:5E:50:A1:5E:8D:15:6C:84:EA:6E:37:CF:88:02:5B:BC:59:74:A1:25:48:5E:A0:69` (debug), plus the release or Play App Signing fingerprint |
| Package | `CIRAVA_ANDROID_PACKAGE` | `com.cirava.app` (already correct) |
| App's server | `CIRAVA_BACKEND_BASE_URL` | `https://<host>` |

Setting `CIRAVA_ANDROID_CERT_SHA256` is also what makes `/.well-known/assetlinks.json` serve, so the
asset-links half needs no separate hosting.

**Release signing is a second, smaller dependency.** `app/build.gradle.kts` declares no
`signingConfigs`, so the release build is unsigned and there is no release fingerprint to publish. For
a Play distribution the fingerprint to use is Play App Signing's, which only exists after the first
upload; for sideloading, a locally generated keystore's. Either way it is a keystore this session
cannot create.

### The ten device steps, unrun

Email sign-in, create passkey, sign out, sign in with passkey, sign out, sign in again, revoke,
verify the revoked passkey fails, verify the email-code fallback still works, verify Credential
Manager signal behaviour. **None has been run**, and none is claimed. They need the HTTPS host above
and the phone, and neither was available.

### Nothing was weakened to get here

Re-verified against the source at closeout, not assumed:

- RP id and origin are both passed to webauthn4j as `ServerProperty(origins, rpId, challenge)` on
  **both** ceremonies (`PasskeyService` registration and authentication).
- The challenge is consumed inside the transaction before verification, with `Expired` distinguished
  from `Invalid`, and is bound to its `(kind, accountId)` — a challenge minted for one account cannot
  complete for another.
- `UserVerificationRequirement.REQUIRED` on both option sets, and `true, true` for user verification
  and user presence in both verification parameter objects.
- Credential binding: the user handle is compared against the stored account, and a duplicate
  credential id is refused.
- A search for a bypass — `skipOrigin`, `anyOrigin`, `disableValidation`, `insecure`, `trustAll`, or
  an `isProduction` branch around origin handling — returns nothing.

The RP id is still `localhost`, which is the point: no localhost or `http://192.168.x.x` origin was
accepted as a workaround, so the gate stays honestly red rather than artificially green.

## 18. The three device gates, and why they are open rather than passed

> **Superseded, and kept because it is the record of what was true when it was written.** The phone
> came back after this section was written. §19 reports the offline gate (five of eight steps, two
> defects), §20 the battery measurement, and the device half of the privacy audit is now clean over a
> 41,948-line Cirava capture. Nothing below was retro-edited into a pass; read §19–§21 for results.

The instrumented suite passed in full at Checkpoint I — 163 tests on a Xiaomi 24117RN76G over Wi-Fi,
`OK (163 tests)`, 397 seconds. MIUI then switched wireless debugging off. At closeout the phone
answers ICMP on `192.168.18.142` and refuses TCP 5555, and no USB device is attached either:

```
ping 192.168.18.142  ->  reply
adb connect 192.168.18.142:5555  ->  failed (10060)
adb devices  ->  (empty)
```

So three gates are **not run**. None is partially credited, and none of the three has a result in this
document that could be mistaken for one.

### The offline gate — not run

Needs the phone and the LAN backend. The eight steps are: create a supported offline operation;
confirm the pending state is encrypted at rest; kill and restart the app; confirm the operation is
still there; restore the network; confirm the server applied it exactly once; confirm the recipient's
realtime state; confirm no duplicate message or execution.

What exists already and is *not* a substitute: `StoredMessagingCodecTest` covers the encrypted
pending record on a JVM, `MessagingFlowTest` covers exactly-once application server-side through the
V011 constraint, and the two-account validation covers the realtime recipient over a socket. The part
no test replaces is the process death between them, which is the whole point of the gate.

### The battery measurement — not run

Needs the phone, and needs it undisturbed for long enough per condition to exceed the measurement
resolution. The five conditions are baseline idle, continuous location sharing, automatic activity
classification, navigation/trip, and automation idle plus evaluation.

Nothing in this phase claims battery-friendly behaviour. The expectation — that classification is
arithmetic per sample inside a foreground service that was already running, adding no wake-ups — is
written down as an expectation and is still unmeasured. A phone's own battery readout moves in whole
percent, so a run has to be long enough that a one-percent step is small against the change; a
twenty-minute run reporting "1% per hour" would be inventing precision the instrument does not have.

### The device half of the privacy audit — not proven

The server half is clean and was re-run at closeout with populated data (below). Both audit scripts
now report a third outcome, **NOT PROVEN**, for every check that reads the device log, because an
empty capture otherwise reads as a pass — and in the Phase 16 script it read as a *failure*, which is
just as misleading in the other direction.

## 19. The offline gate: five of eight steps proven, and two defects found

`OfflineGateTest` is four phases run as four separate `am instrument` invocations, orchestrated by
`infra/local/offline-gate.sh`, which turns the phone's Wi-Fi off and on and force-stops the app
between them. A single test cannot prove that a queued send survives the app dying, because the thing
it would have to survive is its own process.

### What passed, on the Xiaomi

| Step | Result |
|---|---|
| 1. create/send a supported offline operation | **PASS** — a message typed with Wi-Fi off |
| 2. confirm encrypted pending state | **PASS** — the body is not readable in `files/messaging/c-*.bin` |
| 3. kill/restart app | **PASS** — `am force-stop`, then a new process |
| 4. confirm the operation remains | **PASS** — same id, same body, still not claiming to be sent |
| 5. restore network | **PASS** |
| 6. exactly-once server application | **BLOCKED** — see defect 2 |
| 7. realtime recipient state | **BLOCKED** — same cause |
| 8. no duplicate execution/message | **BLOCKED** — same cause |

### Defect 1 — the app wiped its own message store at every cold start. Fixed.

`BackendIdentityRepository.sessionState` is a `StateFlow` whose initial value is `Unauthenticated`,
and `ensureLoaded()` restores the stored session **asynchronously**. `MessagingService.start()`
collected that flow immediately, so the first value it saw was the placeholder — and
`onSessionLocked` treats `Unauthenticated` as a sign-out and calls `repository.wipe()`.

So every cold start destroyed this phone's conversation cache *and its queued-but-unsent messages*,
before anything knew whether there was a session at all.

Observed, not inferred:

```
after phase A        -rw------- 475 files/messaging/index.bin
after am force-stop  -rw------- 475 files/messaging/index.bin
after launching the app   ls: files/messaging/index.bin: No such file or directory
```

The fix is one line — `identity.awaitSessionState()` before collecting, so the flow holds a verdict
rather than a placeholder. `MessagingServiceTest` gains a regression case, and that case needed its
own identity double: the shared one returns whatever the flow already holds, which makes
"Unauthenticated at start" indistinguishable from a real sign-out, and a test written against it
passes with or without the fix. Verified by removing the fix and watching the test fail.

### Defect 2 — the Android app cannot create a conversation on the server. Not fixed.

With the wipe fixed, phases A–C pass and phase D fails: the drained message is refused with
`Failed(reason=ConversationUnavailable)`, and so is a message sent while **online**.

The cause is a missing call, not a bug in the send:

- the server opens a circle conversation at `POST /v1/circles/{circleId}/conversation` and a direct
  one at `POST /v1/conversations/direct/{accountId}`, each returning the server's conversation id;
- `MessagingSyncGateway` has exactly three operations — `send`, `pull`, `acknowledge` — and
  `BackendMessagingSyncGateway` only ever addresses `/v1/conversations/{id}/…`;
- a search of the whole app for either endpoint returns nothing;
- so `MessagingService.openCircleConversation` invents a local id, the server never hears of the
  conversation, and every message sent into it is correctly refused.

Circle messaging from the phone has therefore never worked end to end. Nothing noticed because no
test crosses that seam: the app's messaging screen tests use `FakeMessagingSyncGateway`, the
backend's messaging tests drive HTTP directly, and the two-account validation drives HTTP directly.
It is the same shape as the automation engine having no fact source and the three unwired lifecycle
hooks — a seam with a test on each side of it and none across it.

**Left unfixed deliberately.** Wiring an open-conversation operation through the gateway, the service
and the DI graph is a Phase 16 feature repair, and the closeout brief for this phase is explicit that
no new product work is to be started. It is recorded here, and the gate is reported as blocked rather
than passed.

### Defect 3 — the same wipe, in the circle cache. Fixed.

Defect 1 was a shape, not an incident, so the other `sessionState` collectors in `src/main` were read
for a destructive branch rather than waited on. `CircleSync.start` had the identical one:

```kotlin
SessionState.Unauthenticated, SessionState.Revoked, SessionState.RecoveryRequired, SessionState.Locked -> cache.clear()
```

`CachedCircleRepository.clear` empties the in-memory store *and* deletes the Keystore cache record, and
`CircleSync.start` is called from `Application.onCreate` one line after `messaging.start()` — so every
cold start also threw away this phone's circles, memberships, invitations and events, leaving the app
with nothing to show until a network refresh succeeded. Offline, that is the whole feature missing.

Fixed the same way, with the same one line, and `CircleSyncTest` is new: one case says a cold start
must not clear, and a second says a real sign-out still must. The pair matters — either case alone
would also pass against a `CircleSync` that had simply stopped clearing anything, which is the easy
wrong fix.

The three other collectors are clean and were checked rather than assumed. `PushGateway` reports
`SignedOut`, `LocationCloudService` sets an in-memory `grants` field to null, and the UI's session gate
already calls `awaitSessionState` itself — the reason that method existed before any of this.

## 20. The battery measurement: three conditions measured, and the fourth measured the wrong thing

All four conditions got a full twelve-minute window. Three of them measure what they claim to;
the fourth, which is the one the phase's battery statement would rest on, does not — and says so
rather than being quietly quoted. The gate is therefore **partly met**: idle, foreground use and
foreground collection are measured, and **the cost of continuous sharing by a moving phone is not**.

What follows is every number that was observed, and nothing else.

### What the numbers are, and are not

`infra/local/battery-probe.sh` with `BatteryHoldTest`. The figure is the per-uid estimate from
`dumpsys batterystats`: Android's own power model over this uid's measured CPU, sensor and radio
time. It is **modelled**, not an observed battery-level delta — the phone is on USB power for adb, so
its level cannot fall, and `dumpsys battery unplug` only makes the framework accumulate as though it
had. **No percent-per-hour figure is reported here, and none was measured.**

**The per-uid figure includes the display, and that is not what it was first assumed to do.** This
document and `TESTING.md` both claimed, three times, that `batterystats` attributes the screen
globally and so none of these numbers include it. Condition B's twelve-minute window disproved it:

```
UID u0a403: 45.9 fg: 0.0579 ( screen=45.9 (12m 0s 367ms) cpu=0.0668 (3s 384ms) cpu:fg=0.0579 (1s 38ms) )
```

The display energy is charged to whichever uid is in front. So the headline 45.9 mAh — 229.5 mAh/h —
is the *screen*, and this app's own work over the same twelve minutes is `cpu=0.0668` mAh, about
0.33 mAh/h. Every figure below is therefore given as **total, screen, and the app's own cost**, and
only the last of the three is comparable between a foreground condition and a backgrounded one. The
one-minute pilots hid this: their uid lines carried no `screen=` term at all, so the error survived
until a window long enough to accrue one.

### Condition A — the floor. Measured.

```
duration                   12 min 0 s
battery level start/end    73% / 73%   (on USB power: a level that did not fall proves nothing)
screen on start/end        true / true
network                    Wifi is enabled
major active features      none -- the process is force-stopped
modelled uid cost          below the per-uid reporting cut-off
batterystats uid line      (this uid is not in the estimate block)
```

The uid is absent from the estimate block entirely, which is the floor being genuinely zero rather
than small. That is the one thing this gate can now say without qualification.

### Conditions B and C — measured

Each is one twelve-minute window, screen on, Wi-Fi, phone on USB power. "The app's own cost" is the
sum of the non-`screen` component terms, which is the only figure comparable across conditions.

| Condition | End state (asserted, not assumed) | Total | Display | **The app's own cost** |
|---|---|---|---|---|
| B — foreground, collecting nothing | `app still resumed` | 45.9 mAh | 45.9 mAh | **0.0668 mAh ≈ 0.33 mAh/h** |
| C — `ForegroundUse` collection | `phase=Running hasFix=true mode=ForegroundUse` | 46.0 mAh | 45.9 mAh | **0.164 mAh ≈ 0.82 mAh/h** |

```
B  UID u0a403: 45.9 fg: 0.0579 ( screen=45.9 (12m 0s 367ms) cpu=0.0668 (3s 384ms) cpu:fg=0.0579 (1s 38ms) )
C  UID u0a403: 46.0 fg: 0.0668 ( screen=45.9 (12m 0s 333ms) cpu=0.0678 (3s 175ms) cpu:fg=0.0668 (667ms)
                                 gnss=0.0896 (12s 484ms) wifi=0.00629 )
```

So **collection at the production sampling plan costs about 0.5 mAh/h more than a foreground app
doing nothing** — and the GNSS radio accrued 12.5 seconds in twelve minutes, which is the duty cycle
in `SamplingPolicy` appearing as a measurement instead of a claim. C is the navigation and trip
cadence too, since `ForegroundUse` and `ContinuousSharing` share a plan.

The app's own cost must be summed from the component terms, never taken as total minus screen:
`batterystats` prints the total to three significant figures, so for C the subtraction gives
`46.0 - 45.9 = 0.1` where the components give `0.164` — a 40% error on precisely the number this
gate exists to produce.

### Condition D — ran, and does not measure what it was supposed to

```
state at the end   service=true publication=Preparing activity=Unknown/Low
                   UID u0a403: 0.0966 fg: 0.0000544 fgs: 0.0133
                   ( screen=0.0824 (1s 296ms) cpu=0.0142 (9s 200ms) cpu:fg=0.0000544 cpu:fgs=0.0133 (181ms) )
```

0.0966 mAh over twelve minutes, 0.483 mAh/h, and it would be a flattering headline for continuous
sharing. **It is not one.** `publication=Preparing` and the complete absence of a `gnss=` term say
that no fix arrived and nothing was uploaded during the window. The service was genuinely up
(`service=true`) and publication *had* reached `Sharing` before the hold began, which the test
asserts — it regressed once the window started.

The cause is the power policy doing its job, not a defect. `LocationPowerPolicy.InitialDefaults`
gives the stationary plan `minDisplacementMeters = 25f`, and the phone was flat on a desk, so the
platform owed it no fixes at all. What D therefore measured is **continuous sharing by a stationary
phone: 0.0142 mAh of CPU in twelve minutes, about 0.07 mAh/h, and no GPS whatever.** That is a real
and reassuring number — an idle sharer costs almost nothing — but it is *not* the cost of sharing by
a phone that is moving, and the phase may not use it as one. Measuring that needs the phone carried
25 m repeatedly for twelve minutes, which needs a person.

**The probe printed "all requested conditions produced a measurement" for this run, and was wrong to.**
It checked only that a report arrived, not that the condition held, so the end state it had faithfully
recorded went unenforced. `battery-probe.sh` now takes a required end-state substring per condition —
`publication=Sharing` for D, `hasFix=true` for C, `app still resumed` for B — and reports
**CONDITION NOT ESTABLISHED** otherwise. The same oversight in a quieter form would have published
0.483 mAh/h as the cost of continuous sharing.

### What is structural rather than unmeasured

Two of the five conditions the brief names are not separable, and saying so is not an excuse for not
measuring them:

- **Automatic activity classification.** `LocationCloudService.send` calls `classify(sample)` inline,
  on a sample the upload already held. There is no timer, sensor, wake-up or request of its own.
  Condition D would include it; switching it off means removing it from the product.
- **Automation idle and evaluation.** The app schedules nothing periodic at all. No `WorkManager` or
  `AlarmManager` dependency in the version catalog or `app/build.gradle.kts`, no `JobScheduler`, no
  `setExact`/`setInexactRepeating`, no receiver in the manifest — checked, not assumed. Rules are
  evaluated server-side; the phone creates one and reads its history from a screen somebody has open.

Navigation and an active trip are not separate either: `SamplingPolicy` gives `ForegroundUse` and
`ContinuousSharing` the same plan, so condition C *is* the navigation cadence.

### What the phase may and may not say about battery

It **may** say, with a measurement behind each one:

- a stopped Cirava costs nothing at all — its uid does not appear in the estimate block;
- the app in front, collecting nothing, costs about **0.33 mAh/h** of its own;
- location collection at the production plan adds about **0.5 mAh/h** on top of that, with the GNSS
  radio awake 12.5 seconds in twelve minutes;
- a stationary phone sharing continuously costs about **0.07 mAh/h** and wakes no GPS, because the
  plan's 25 m displacement threshold means it asks for nothing.

It may **not** say that continuous sharing is battery-friendly in use. The only condition that would
support that is a moving phone, and condition D could not produce one on a desk. Nor may any figure
here be restated as a percentage of battery per hour: none was measured, and the phone was on USB
power throughout, so no battery level in this section ever fell.

The remaining measurement needs a person carrying the phone — 25 m of displacement, repeatedly, for
twelve minutes — and is recorded as owner-run rather than as a result.

### Two mistakes this harness cost, both recorded so they are not repeated

- A one-line edit to `battery-probe.sh`, applied ten minutes into a fifty-minute run, killed it with
  `syntax error near unexpected token ';;'`. Bash reads a script incrementally; shifting the byte
  offsets under a running interpreter breaks it. Three of four conditions were lost to that.
- `ActivityScenario.launch` never returns on this phone, and three wrong diagnoses were published
  before that was established. The symptom: a run sits well past `TestRunner: started:` with the
  launcher still `topResumedActivity`, never reaching a marker the test logs two lines in, and
  `am instrument` reports nothing either way. It was blamed first on a detached run killing
  `UiAutomation`'s binder, then on a stale app process from an aborted run — both plausible, both
  asserted too confidently, neither true: the hang survived re-attaching `-w` and survived a
  force-stop. What settled it was evidence rather than reasoning. `am start -W -n
  com.cirava.app/.MainActivity` brought the activity up cold in 3.8 s with `Status: ok`, and a
  screenshot showed it rendering the circle list normally — so the app was never the problem.
  `ActivityScenario.launch` waits on `Instrumentation.waitForIdleSync` as well as the lifecycle, and
  this gate needs the app *visible*, not lifecycle control over it. `BatteryHoldTest` now calls
  `startActivity` and polls `dumpsys activity activities` until Cirava is the resumed activity,
  which is both smaller and checkable.
