# ADR 0046 — Driving intelligence, smart automation and passkey hardening

**Status: DRAFT** (Phase 17 Checkpoint A). Decisions are recorded as they are made; anything still
open says so. Finalised at Checkpoint I.

Audit and gap analysis: `docs/plans/phase-17-plan.md`.

## Context

Phase 9 built driving as a device-local, evidence-first model with deliberately modest claims. Phase 14
built trips, routes, ETA and navigation. Phase 15 built the planner and the `Venue`. Phase 16 built the
messaging and safety server and, in doing so, established the patterns this phase reuses: idempotency
as a database constraint, an append-only change log, realtime delivered by account, and authorization
decided by the one shared `PermissionEvaluator` against real rows.

Two things are missing from the product, and one is broken.

Missing: Cirava can say *what* somebody's phone is doing only if they first press "Start driving", and
it can carry no activity to anybody else. And there is no way to say "when Mum gets home, tell me" —
no automation of any kind exists.

Broken: passkeys. `AuthEntryScreen` offers "Use a passkey" and it does not work on the real phone.

## Decisions

### 1. Phases 17 and 18 are combined, and the subsystems are not

Driving intelligence and automation share infrastructure — the five-minute maintenance pass, the
outbox, the realtime hub, the notification pipeline — and automation is close to pointless without
facts to consume, so shipping them together avoids building an engine with nothing to feed it.

They are combined **for velocity, not for coupling.** Activity produces facts and knows nothing about
rules; automation consumes facts and knows nothing about classifiers. Passkey hardening touches
neither and is sequenced first only because it is the one thing in the product that is currently
broken in the user's hands.

### 2. Automatic activity is not a trip, and the audit found half of it already built

`DrivingEvidencePolicy.assess` already delegates to a passive read that takes **no session** and is
already rendered on the driving screen. Pressing "Start driving" was never what made classification
possible; it made *distraction counting* possible. So the brief's premise is right and the fix is
smaller than it looks: extend the taxonomy, add a transition model, and give activity a way off the
phone.

An activity is a reading about movement. A trip is a declared intent with an origin, a destination, a
route, an ETA and an arrival. A person can drive with no trip and can have a trip while walking. They
stay separate models, and nothing in this phase adds to navigation.

### 3. "Start driving" stays, with its real purpose written down

§5 of the brief asks whether the control has a purpose beyond manual classification. It does: a
`DrivingSession` is the consent boundary for `InteractionSummary` — the counts of app-opens and
screen-ons during a declared drive (ADR 0026). Counting when somebody picked up their phone is
something to do because they asked, never because their speed looked like driving. The session also
scopes a `DrivingShareGrant`.

So the screen is reframed rather than rebuilt: automatic activity is the default reading at the top,
and the button becomes opt-in distraction awareness, labelled as such.

### 4. Activity is classified on the publisher's device, from data already consented to

The device has the whole sample stream — cadence, accuracy, the samples it discarded. The server has
only the points it was sent. Classifying on the device is both better and smaller: it derives no new
inference from location on the server, and it needs no new consent.

The reading travels as two optional fields on `LocationPointDto` and `MemberLocationDto`, defaulted so
older clients are unaffected.

### 5. No `ACTIVITY_RECOGNITION` permission, and cycling is capped because of it

Google's Activity Recognition Transition API would genuinely separate walking from cycling. It needs a
dangerous-level runtime permission over a continuous inference about a person's body, plus a Play
data-safety declaration, and the existing location stream already carries speed under consent given
for exactly this data.

The honest consequence: **`Cycling` can never be reported as `High` certainty.** A fast walk and a slow
bicycle overlap, and so do a bicycle and congested traffic. The cap is a recorded cost of not taking
the permission, not an oversight, and promoting it is a deferral with its price written down.

### 6. Hysteresis is part of the model, not part of the UI

Five states can flap where one promotion could not. `ActivityPolicy.advance(current, candidate, now)`
promotes a candidate only after it has held for `dwell`, and a gap beyond `maxGap` yields `Unknown`
rather than a stale answer. This generalises the existing `likelyAfter`/`maxGap` run logic from one
transition to all of them. Debouncing in a composable would be a display trick; here it is the model,
so the server, the app and the tests all agree on what flapped.

### 7. Activity visibility is the location grant's answer, never circle membership

A reader sees a member's activity exactly when the existing grant lets them see that member's
position. Activity is strictly less than a coordinate, so it needs no new grant — and a member who is
not shared with sees *nothing*, not `Unknown`, because "unknown" is a claim about the world and
"not shared" is a fact about consent.

Open at Checkpoint C: whether this is `ViewLocation` reused or a new `ViewDrivingActivity`. A new
action that always returns the same answer as an existing one is a liability, so the default is reuse
and the decision is made from the code.

### 8. Facts are product-level, and the classifier stays private

Automation consumes `DrivingStarted`, `WalkingStarted`, `TripApproaching`, `PlaceEntered` and so on —
each with a stable `factId` so idempotency has something to key on, and a `chainId`/`depth` so loops
terminate. `EvidenceReason` and `MovementLevel` are not facts: exposing them would make every future
tuning change a breaking change to people's rules.

### 9. A rule is a bounded sentence, not an expression tree

Trigger + AND-list of conditions + action. No nesting, no operators, no scripting. A person must be
able to read their own rule and work out why it did or did not fire; an expression language makes that
impossible for exactly the people this product is for.

`AutomationSummary.of(rule)` lives in `shared` so the builder's preview and the server's notification
text are generated from one place and cannot drift apart.

### 10. Authorization is evaluated at execution, against the action's own action

This is the most important decision in the phase. A rule is a standing **intent**, never a standing
**grant**. At execution the engine rebuilds an `AuthorizationContext` from current rows and asks the
shared evaluator for the permission the *action* needs — `ViewLocation` to reveal a location,
`SendMessage` to send, `CreateGathering` to create — not merely `ExecuteAutomation`. If consent was
withdrawn after the rule was written, the execution fails and is recorded as denied.

The two-device gate exists to prove exactly this and nothing else.

### 11. Execution placement follows the data, not convenience

Device for facts that never leave it — battery, charging, screen — and for personal rules with local
actions. Server for circle rules, gathering and trip triggers, and anything touching another person.
Place triggers are evaluated **on the device that owns the place**, because saved places are
device-local by the Phase 15 decision; only a place id and a time cross the wire, never a coordinate.

### 12. Idempotency is a constraint, and cooldowns are separate from it

`UNIQUE (automation_id, version, fact_id)` on the execution table, the same move V011 made for
messages: a retry cannot become a second notification because the database will not let it. Cooldowns
are a different question — "not again for ten minutes" — and get their own table rather than being
smuggled into the uniqueness key.

### 13. Scheduling reuses the five-minute pass

The pass already carries accounts, email codes, passkey challenges, idempotency, circles, location
retention, planner reminders, safety and messaging upkeep. Time triggers and `next_evaluation_at` ride
it too. No Android loop and no second timer: a rule about "after 18:00" does not need a tighter cadence
than five minutes, and a second scheduler is a second thing to get wrong.

The audit found that the entire pass is started inside `if (config.outbox.enabled)`. Nothing runs with
the outbox off today, so this is latent — but automation will not be the fifth subsystem to inherit an
undocumented coupling, so it is either fixed or written down before automation depends on it.

### 14. Gathering creation is the missing feature, and the venue model is already right

`Venue(label, coordinate, address?, source)` already satisfies the brief in full: compact,
server-owned, no Google payload, no SDK type, and a `toString` that prints neither the label nor the
coordinate. `CreateGathering` is already `Allowed(ActiveMembership)`, so any active member may create
one while editing stays the host's.

What does not exist is any screen that calls `createGathering` — the gateway, the ViewModel and the
tests are all there and nothing reaches them. The picker reuses `GoogleMapAdapter.onMapLongClick` for
pick-on-map and `PlaceSearchViewModel` for Places, and Navigate continues to go through
`GatheringNavigation.destinationOf` into the Phase 14 trip flow. No new venue model, no new navigation
path, no route computed in the planner.

### 15. Passkeys are not broken in the code; the relying party does not exist

Observed on 2026-09-28 against the LAN backend: `rp.id` is `"localhost"`,
`/.well-known/assetlinks.json` answers **404**, and the accepted origin is `http://localhost:8080`
rather than this app's `android:apk-key-hash:…`. Credential Manager validates the app against
`https://<rpId>/.well-known/assetlinks.json` **before** the server is consulted, so the ceremony fails
without a single request reaching `PasskeyService`.

The server is a competent relying party — server-generated 32-byte challenges burned under
`FOR UPDATE` before any validation, single use, 5-minute TTL, discoverable credentials, user
verification required, user handle compared against the stored account, `excludeCredentials`
populated, sign count tracked. `V1Routes.assetLinks` refuses to register at all without configured
fingerprints, so a misconfigured deployment 404s rather than publishing a wrong statement.

The conclusion is uncomfortable and is stated at the front of the plan rather than at the gate:
**no app-side work can make passkeys succeed until an HTTPS relying-party host exists, and that is
owner-run.** `infra/cloud/` already models it; Cloud Run was chosen in Phase 11e precisely to be "an
HTTPS host for the passkey RP id and asset links without a domain".

### 16. RP ID, origin and Digital Asset Links

The RP ID is the backend's public HTTPS host — the `*.run.app` host until a domain exists. The accepted
origins are that HTTPS origin **plus** `android:apk-key-hash:<base64url sha256 of the signing
certificate>` for each build that must work. `assetlinks.json` is served from the RP host over HTTPS,
with both `delegate_permission/common.handle_all_urls` and
`delegate_permission/common.get_login_creds`, carrying the package and the SHA-256 fingerprints.

The Maps SHA-1 restriction and the Digital Asset Links SHA-256 association are different things for
different purposes and are not to be confused; the Routes API key stays backend-only and the Android
Maps key stays Android-restricted, unchanged by this phase.

### 17. No security check is weakened for local development

`http://192.168.x.x` is not a WebAuthn origin and will not become one. Production config already
refuses `rpId = "localhost"` and any `http://` origin outside the Local profile; that guard is correct
and stays. The answer to local development is an HTTPS endpoint, not a disabled check. A passkey flow
that works because verification was turned off is a failure wearing a success's clothes.

### 18. Debug and release are modelled separately

`app/build.gradle.kts` has no release signing config, so `assembleRelease` currently produces an
unsigned APK. Debug and release certificates are different associations, and both fingerprints belong
in `CIRAVA_ANDROID_CERT_SHA256` once a release certificate (or Play App Signing) exists. Until then the
release path is documented as prepared-but-unverified rather than claimed.

### 19. A failure the user cannot act on is a defect

`PasskeyCeremonyRunner` currently maps every `CreateCredentialException` and `GetCredentialException`
to one value, so "no credential provider", "this app is not associated with that domain", "the screen
lock check failed" and "the server refused the assertion" all read *"Passkeys aren't available on this
device yet"*. That is not only bad copy — it is why this has been hard to diagnose. Typed causes, drawn
from the exception subclasses and `type` strings, replace it. Cryptographic detail stays out of the UI.

### 20. Revocation is signalled to the credential provider

A passkey removed server-side, or an account deleted, must not leave a credential in the provider that
offers to sign in forever. The Credential Manager signal API is used where supported. Cirava stores the
public credential; the provider holds the private key; neither pretends to hold the other's half.

### 21. Privacy: routines are the sensitive output, not coordinates

Driving plus automation reveals where somebody works, when school ends and who is home when — a
routine, assembled from data each piece of which looked innocuous. So: no coordinate in a driving
summary, a fact, a rule, an execution record or any log; place triggers travel as a place id; rules are
never logged, because a rule is a sentence about a family's habits; notification payloads carry a
target and a deep link, not the trigger's detail; execution history is bounded and scoped. The
messaging privacy scan extends to the new tables, using the same sentinel technique that made it exact
rather than heuristic.

### 22. Retention keeps summaries, not telemetry

The device keeps ended sessions for 7 days and at most 20, unchanged. The server keeps a summary per
session — times, duration, distance, certainty, an optional trip — and no sample. Execution history is
bounded. Nothing keeps a speed trace or a route, which is the same line ADR 0025 drew and V012 held for
safety.

### 23. Scale

A fact selects candidate rules by trigger type and scope against an index; nothing scans the automation
table, polls every rule, or loads all driving history. Bounded windows, the outbox for dispatch, Redis
for the counters it already holds, batch reads instead of per-member permission queries.

## Deliberately deferred

- `ACTIVITY_RECOGNITION` and therefore high-certainty cycling (decision 5).
- Automation actions beyond notify / remind / task / announce / message.
- Nested or boolean-operator conditions (decision 9).
- Driving scores of any kind: no rating, no risk number, no inference about health, mental state or
  dangerousness. Insights stay descriptive — "you drove for 48 minutes".
- Emergency escalation, unchanged from ADR 0045.
- End-to-end encryption, and no claim of it.
- A release signing certificate, and therefore a verified release passkey association (decision 18).

## Open at the time of this draft

- Whether activity visibility reuses `ViewLocation` or needs `ViewDrivingActivity` (decision 7).
- Whether Android's Credential Manager reads the legacy `requireResidentKey` field, which webauthn4j
  currently emits as `false` alongside `residentKey: "required"`. To be verified, not assumed; the fix
  is one line either way.
- Whether the maintenance pass's outbox coupling is fixed or documented (decision 13).
- One migration or two (V014 alone, or V014 driving plus V015 automation).
