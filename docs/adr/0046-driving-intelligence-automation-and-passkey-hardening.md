# ADR 0046 — Driving intelligence, smart automation and passkey hardening

**Status: DRAFT** (through Phase 17 Checkpoint B). Decisions are recorded as they are made; anything
still open says so. Finalised at Checkpoint I.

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

## Settled at Checkpoint B

### 24. `requireResidentKey` is sent as `true`, rather than waiting to find out whether it matters

The open question was whether Android's Credential Manager reads the WebAuthn Level-1 boolean.
Answering it empirically needs the HTTPS host that does not exist yet, and the cost of being wrong is
asymmetric: a non-discoverable credential enrols successfully and is then **unfindable**, because
`authenticate/options` sends `allowCredentials: []` by design. That failure looks exactly like
"passkeys don't work" with every check passing — the worst kind of bug to be holding when the
hardware gate finally runs. The spec says the boolean SHOULD be true when `residentKey` is
`required`, so it is now passed explicitly through webauthn4j's four-argument constructor, and a test
asserts both fields in the emitted document. The question is closed by conforming rather than by
experiment.

### 25. The challenge burn is protected from the exception that could have undone it

Found by writing the test for decision 15's burn-before-validate claim, which turned out not to hold
for every input. `register` and `authenticate` consume the challenge inside the same transaction that
verifies the credential, and only `VerificationException` and `DataConversionException` were caught.
A malformed document throws neither — posting `{}` escaped the lambda, **rolled the transaction back,
and left the challenge live for another attempt.** That is the exact hole the ordering exists to
close: "keep trying until the signature checks out" becomes possible again.

Both now catch `Exception` around the read and the verification and return a refusal with the
challenge spent. Broad catches are usually a smell; here the breadth is the point, because the
invariant being protected is *the transaction commits the burn no matter what the input was*. The
exception's class name is logged and nothing from the document is.

### 26. The maintenance pass is fixed, not documented

The audit offered both. Fixed: `startMaintenance` now runs regardless of `config.outbox.enabled`.
Leaving it documented would have meant a deployment could switch off event dispatch and silently lose
a safety guarantee — the pass is what makes the **server** notice a missed check-in — and automation
would have become the fifth subsystem depending on a coupling nobody had written down. The regression
test asserts an expired WebAuthn challenge is purged with the outbox off, which is the state every
test in this repository already ran in, and which is why nobody had noticed.

### 27. One failure, one thing the person can do

`AuthFailure` went from three passkey values to eleven, mapped from Credential Manager's exception
subclasses and DOM errors. `SecurityError` → `PasskeyAppNotAssociated` is the important one: it is what
a misconfigured relying party actually produces, and its message says *"this isn't your phone's
fault"*, because the previous wording sent people to look at their own settings for a fault that was
Cirava's. `AuthCopy` holds every sentence in one exhaustive `when`, so adding a cause is a compile
error until somebody writes what to say about it, and the sign-in screen and the account screen can no
longer word the same cause two different ways. A test asserts no two failures share a headline and
that none of them leaks a challenge, an origin, a signature or a credential id.

### 28. A diagnostic that answers the question the audit had to answer by hand

`GET /v1/auth/passkeys/configuration` reports the relying-party id, the HTTPS origins, the Android
origin count, the package, the certificate fingerprints and typed problem codes. Unauthenticated,
because the sign-in screen is where it is needed and every field is already public — the rp id is in
every options document the server hands any caller, and the package and fingerprints are what
`assetlinks.json` exists to publish. Fingerprints are **listed rather than counted**, because the one
check only the app can make is comparing its own signing certificate against them.

`PasskeyDiagnostics` on the device reads this build's own package and certificate SHA-256 and does
that comparison, which makes the debug/release distinction of decision 18 concrete:
`ThisBuildCertificateNotPublished` is a debug build against a server that only knows the release
certificate, and it is reported as such instead of as "passkeys aren't available".

## Settled at Checkpoint C

### 29. Automatic activity adds **no** authorization action, and that is the finding

Decision 7 left open whether activity visibility reuses `ViewLocation` or needs a new
`ViewDrivingActivity`, to be decided from the code. The code says neither is needed, and the brief's
own §68 — *"only introduce actions actually required by the audited domain"* — is why that matters.

An activity is a reading derived from the location samples the person is already sharing. `ViewLocation`
is consent-gated on a `LocationShareGrant` from target to subject and consults nothing else; that is
exactly the question "may this reader see where this member is", and activity is strictly less than a
coordinate. A second action would have to answer identically forever, and after Phase 16 we know what
that costs: a new action needs its own golden cases replayed against real rows, and two rules that must
agree are two rules that can drift.

Driving **summaries** are likewise covered: `Action.ViewDriving` already exists, consent-gated on a
`DrivingShareGrant` — the grant chain's second link — which is the right gate for driving history
precisely because history reveals routine and a single position does not. Both actions already carry
golden cases (nine for `ViewLocation`, four for `ViewDriving`).

So the plan's `ViewDrivingActivity` and `ViewDrivingSummary` are **not** introduced. The automation
actions remain as planned, because nothing existing answers "may this person create a rule in this
circle".

### 30. Hysteresis state is a value the caller holds, not state a service hides

`ActivityPolicy.advance(state, evidence, now)` takes the previous `ActivityState` and returns the next
one plus any transition. Hysteresis cannot be a function of one sample — it needs the current reading,
the candidate trying to replace it, and when that candidate first appeared — and putting those in a
service would make the rule untestable without a clock and a device. As a value, the whole thing is
exercised by a list of speeds.

Three consequences the tests pin. A candidate is dated from **when it first appeared**, not from when
it was promoted, so a reading's run length and therefore its certainty are honest. A disagreeing
sample **clears** a candidacy rather than pausing it, so a change has to be sustained rather than
merely frequent. And a gap longer than `maxGap` yields `Unknown` rather than carrying the last claim
forward — because a tunnel, a flat battery and a closed app all look identical from here, and the
honest answer after two silent minutes is "I don't know".

### 31. Becoming `Unknown` produces no fact

A transition *to* `Unknown` is the absence of evidence, not an event. A rule firing on "we stopped
knowing" would fire on a tunnel, and its owner would read that as something having happened. So
`ActivityFacts.of` returns null for it, and `endedDriving` — which exists so that "tell me when Dad
stops driving" need not enumerate walking, cycling and stationary — returns null for it too.

## Settled at Checkpoint D

### 32. Activity lives on the row that already holds the position

V014 adds `activity`, `activity_certainty` and `activity_at` to `latest_locations` rather than
creating a table. It has exactly that row's lifetime, authority and audience: derived from that
point's own sample stream on the publisher's device, replaced by the next upload, visible to whoever
the location grant already admits. A separate table would need its own retention, read path and
authorization, all of which would have to agree with these forever.

Three constraints carry the model into the schema. The three columns are null together or not at all,
because a kind with no certainty reads as a confident one. The vocabulary is a `CHECK` rather than a
lookup table, because five values are a product decision and adding one should not be possible with an
`INSERT`. And **`Cycling` cannot be `High` in the database either** — the domain refuses to construct
it, the service refuses to accept it, and the schema refuses to store it, so a future writer that
bypasses the domain cannot smuggle it in.

### 33. An upload that cannot classify keeps the last activity, rather than erasing it

The upsert uses `COALESCE` for the activity columns, not `EXCLUDED`. A point with no speed, an
approximate fix or a mocked location is still worth storing, and making it blank the activity would
mean the reading flickered out every time a sample degraded. The reader re-derives staleness from
`activity_at` exactly as it already does for the position from `captured_at`, so a kept activity cannot
be mistaken for a current one — and `ActivityCopy` says *when* instead of *what* past two minutes,
because "driving" four minutes ago reads as current and is nearly worthless.

### 34. Driving summaries are the subject's own, because the grant that would share them has no table

The plan proposed gating cross-member summary reads on `Action.ViewDriving`. The audit of this
checkpoint found that `DrivingShareGrant` **has no server table at all** — it is device-local from
Phase 9, which is exactly why `CircleAuthorityParityTest` skips every `ViewDriving` case by shape. So
a cross-member read could not have been authorized by the person's consent; it would have been
authorized by something standing in for it.

Rather than invent a `driving_grants` table and the consent UI it needs, summaries are self-scoped:
no `{accountId}` in any path, no circle, and therefore no `PermissionEvaluator` call, because there is
no question — the subject of every read is the bearer of the token, the way `/v1/account` works.
Sharing driving history is deferred with that reason recorded rather than approximated. This corrects
decision 29's aside about `ViewDriving` covering summaries: it covers the *question*, but nothing on
the server can answer it yet.

### 35. Insights are descriptive, and the test says so by what it forbids

Counts and sums of things that happened: drives, seconds, metres, the longest of each. The totals are
computed in SQL rather than by loading rows, because "load all driving history" is on the brief's list
of things not to do and an aggregate that starts as a `map { }` over a page is how it begins.
`SUM(distance_meters)` is null when nothing in the window measured one — the honest answer, not zero.

`DrivingFlowTest` asserts the totals and then asserts the response contains no word that reads as a
judgement: no score, rating, risk or verdict. A driving score is a judgement a family-safety product
has no business making, least of all from a speed trace it deliberately does not keep.

## Settled at Checkpoint E

### 36. There is no `ExecuteAutomation` action, and that absence is the design

The plan listed one. Writing the engine showed it would be actively harmful: a second, weaker gate
that *looked* like authorization. `AutomationEngine.permissionFor` returns the permission the
**action** needs — `SendMessage` to message, `CreateAnnouncement` to announce, `ManageTask` to add a
task, `ViewCircle` to notify — and `null` for a reminder to oneself, which means "nobody else is
involved" and never "allowed". A `Decision.Run` cannot be constructed without carrying that
permission, so there is no path from a fact to an action that skips the question.

### 37. Ownership is decided before the circle gate, and the consequence is pinned

A **personal** rule has no circle, so a gate that begins by loading one makes a rule about somebody's
own phone unanswerable. `EditOwnAutomation` and `DeleteOwnAutomation` are therefore decided before
the gate from the resource's own `owner` — the third application of the `MessageResource` principle,
after trips and messages.

The consequence is deliberate and now has a golden case: somebody removed from a circle **can** still
delete the rule they wrote in it. Edit-time authorization protects the author; execution-time
authorization protects everybody else. The three gate sweeps route through one helper that states this,
so "denied for a different reason" stays a decision rather than a hole.

Editing and deleting belong to the owner and to **nobody** else — not an admin, not the circle's
owner, each with a case of their own. A rule is a sentence somebody wrote about their own life, and
rewriting it would be writing in their voice; an owner who objects can remove the member or the
circle, which are their decisions to make.

### 38. A condition that cannot be observed fails closed

Battery, charging, gathering-invitation, an unparseable zone: each denies when it cannot be evaluated
rather than defaulting to true. A rule that fires when its own test could not be answered does
something its author did not ask for, and "it fired anyway" is the worst possible answer to "why did
my phone buzz".

### 39. Idempotency is checked before the cooldown, because they mean different things

Both suppress the action. To whoever reads the execution history they are not the same: *"we already
did this"* and *"we are deliberately not doing it again"*. The execution key is
`(automationId, version, factId)` — version included, so an edit cannot let a fact already acted on be
acted on again, and so an in-flight execution cannot inherit the new rule's permissions.

The default cooldown is ten minutes rather than zero. The common mistake is a rule firing on something
that recurs faster than its author imagined — a place boundary the GPS straddles, a drive that pauses
at a junction — and the cost of that mistake lands on somebody else as a notification storm.

### 40. Two bugs the summary tests found, worth recording because both were silent

`AutomationSummary` **ignored the locale it was handed**: `ofLocalizedTime` falls back to the JVM
default, so a sentence rendered on a server and previewed on a phone would have disagreed about the
one thing one generator exists to keep identical. And `TripWithin`'s cap was an arbitrary hour, which
refuses "tell them when I am ninety minutes away" — an ordinary thing to want on a long drive. Four
hours now, still bounded, because past that an ETA is a guess and a rule firing on it would be acting
on one.

## Settled at Checkpoint F

Written up after Checkpoint H, which is why its numbers run on from there rather than sitting between
Checkpoints E and G. The section is in checkpoint order; the numbering follows when each decision was
recorded, and the gap is left visible rather than closed by renumbering the ones above.

### 51. Idempotency is a primary key, not a convention

`automation_executions` is keyed on `(automation_id, version, fact_id)`. A rule that has already acted
on a fact cannot act on it again because the insert fails, not because something remembered to check.
`version` is in the key deliberately: an edited rule is a different rule, and the edit is the one
moment where acting again on an old fact is correct rather than a duplicate.

This is the third table in the project to take that shape, after V011's messages and V014's driving
summaries, and for the same reason — a convention holds until two requests race.

### 52. The wire format uses the serializer's default discriminator, because a trap is worse than a preference

`TriggerDto`, `ConditionDto` and `ActionDto` are polymorphic, and the discriminator is `type` — the
`kotlinx.serialization` default. The first attempt named it `kind`, which read better and meant every
create returned 400: the encoder on the other side emitted `type`, and nothing in either the compiler
or the tests noticed until a round trip ran end to end.

Recorded because the lesson generalises past this field. A wire format that needs a non-default
setting on both sides to work has a trap in it, and the cost of the trap is paid by whoever writes the
next client.

### 53. A personal rule has no circle, so it cannot be authorized by loading one

`CircleAuthority.authorize` reads a circle first, so routing a null-circle rule through it refused
every personal automation with 403 `CircleNotFound` — a true statement about a circle that was never
involved. `AutomationService.authorizeOwnership` now calls `PermissionEvaluator.evaluate` directly
with an empty context for those rules, which is the same evaluator and the same table of answers,
reached without inventing a circle to satisfy the lookup.

### 54. The partial indexes are the firing path, and nothing else

`automations_circle_trigger_idx` and `automations_subject_trigger_idx` are partial on enabled rules,
because a disabled rule is never a candidate and has no business being scanned. `automations_due_idx`
serves the maintenance pass. Every one of them exists for a query that is actually run; none is there
in case something later needs it.

## Settled at Checkpoint G

### 41. Automation keeps no local store, deliberately unlike messaging and safety

Those two keep an encrypted device record because a message and an alert are **content** somebody
would lose. A rule is a **setting**, and a circle rule has to be evaluated somewhere both people's
phones are not — so a phone-only copy could show a rule as "on" while nothing could ever fire it.

With no backend address the screen says automation needs an account service **and why**, rather than
rendering an empty list that reads as "you have no automations". What is kept locally is the pending
state of a write: a save that has not been confirmed shows "Waiting to sync" rather than "Saved", and
an offline save stays pending rather than becoming an error, because the write may yet land (§52).

### 42. The builder offers a subset of what the domain can express, and the gap is a finding

`AutomationAction.Notify(member)`, `EntersPlace` and `AboutMember` are all expressible and none is
offered, because **this app has no source of member display names**. `Membership` carries a role and a
state; the planner labels circles only. A picker showing `acct_7f3a…` would be worse than no picker,
so the builder offers "my circle" and "me", and `AutomationSummary` renders an unknown name as
"someone" rather than an id.

Saved places are the same shape of gap for a different reason: they are device-local by the Phase 15
decision, so the server's rule carries an id this phone may not recognise and the sentence says "a
place". Both are recorded rather than worked around, because the honest fix is a name source and not a
clever label.

### 43. An option that cannot work is not shown

The circle-only actions — announce, task, message, tell-my-circle — are hidden on a personal rule
rather than offered and then refused at save. Changing the scope drops an action that no longer
applies instead of keeping it to fail later. The domain refuses all of this anyway; the builder's job
is to never present it.

## Settled at Checkpoint H

### 44. Gathering creation was the audit's third finding, and it is a missing feature rather than integration work

`PlannerGateway.createGathering`, `BackendPlannerGateway`, `PlannerViewModel.createGathering` and
tests for all three have existed since Phase 15. Nothing in the app called any of them: there was no
screen, and no route. So the work here is the screen and the venue picker, and everything underneath
them was already built and already tested.

**Any active member can create one.** That is not a new decision — `CreateGathering` has been
`Allowed(ActiveMembership)` since Phase 15, alongside posting an announcement. The control sits on the
calendar rather than behind a role check because the authority was never the thing that was missing.

### 45. A venue is optional, and the screen says so before anybody has to find out

A gathering with no venue is valid in the model and stays valid in the UI. What it cannot do is offer
directions, and that one consequence is stated at creation — "A gathering works without one — it just
can't offer directions", and "With a venue, everyone invited gets a Navigate button" — so leaving it
out is a choice rather than something discovered later when nobody can get there.

### 46. Three ways to choose a venue, because the model already has three sources

Search, a point on the map, and a saved place map exactly onto `VenueSource.ProviderPlace`,
`MapPoint` and `SavedPlace`. Nothing new is modelled; the picker's whole job is to produce a `Venue`,
which is already compact, server-owned, SDK-free and never logged. The domain's own `require`s are the
only validation — a label the model will not accept produces nothing rather than a trimmed guess,
because a silently altered venue name is a venue nobody chose.

A map point has no name, so the person gives it one and the button stays disabled until they do.
Coordinates are not a label anybody recognises, and the label is what the whole circle reads.

### 47. The map's long press means two different things, and the planner decides which

While a gathering is being given a venue, a long press is that venue; otherwise it is a new saved
place. `MapEvent.CreatePlaceAt` is intercepted in the navigation host rather than in the map, which
has no reason to know the planner exists. `PlannerViewModel.venuePointPicked` clears `pickingOnMap` as
it stores the point, so a later long press made for an entirely different reason cannot silently
change a gathering.

The draft lives in the view model, not the screen: choosing a point means leaving the create screen
for the map and coming back, and a draft held in a composable would not survive that. Which tab the
picker is on is `rememberSaveable` for the same journey — a person who returns from the map to the
Search tab, with their point hidden behind it, would reasonably conclude the map did nothing.

### 48. A build with no place provider says so, and the other two ways still work

The picker takes a nullable search host. With none, the Search tab states that this build has no
provider and names the map and saved places, rather than rendering a box that cannot answer. The
provider's name, its quota and its keys appear in none of the copy: the person did nothing, can do
nothing about it, and none of that is theirs to be shown.

### 49. Choosing a saved place copies its name, address and point — and the screen says that out loud

Saved places are device-local and private by the Phase 15 decision, so a venue is a copy rather than a
reference (decision 12 of ADR 0044). That is the one thing here that would surprise somebody, so it is
stated on the tab that does it. The address is carried across and shown in the list, because two saved
places can share a name and the one going on an invitation is the one everybody has to find.

### 50. Invitations are offered only when there is something to offer

The create screen's invite section renders nothing when there are no names, for the same reason the
automation builder offers no member picker: **this app still has no source of member display names**
(decision 42). A gathering created without invitations is still created and still visible to the
circle, so nothing is blocked by the gap — but it is the same gap, now in a second place, and it is
recorded rather than papered over with identifiers.


### 55. The engine had nothing feeding it, which is why two bugs in it were invisible

Outside the tests, the only caller of `AutomationService.onFact` was the scheduled pass. Every reactive
trigger — a trip starting, a gathering being cancelled — was a rule a person could write, save, see
listed as enabled, and never once have fire. Found while wiring Checkpoint H's gathering triggers, and
fixed here rather than recorded, because a feature that cannot fire is not a feature.

The bug it hid is decision 57: a threshold that was never compared, in a subsystem where nothing
had ever reached the code that was supposed to compare it.

### 56. `AutomationFacts` is an interface because the dependency genuinely runs both ways

A gathering emits a fact; a rule's action creates a task **through the planner**. So the planner
cannot depend on `AutomationService` directly. `FactBus` is a one-field holder connected once in
`Backend`, and `AutomationFacts.None` is what a deployment without automation gets — the emitting
services then behave exactly as they did before, with no branch anywhere saying so.

Unconnected, the bus drops the fact rather than queueing it. A fact is about a moment, and replaying
one later would act on something that had already stopped being true.

Every fact is emitted **after** its transaction, never inside it. A rule acting on a cancellation
whose transaction then rolled back would have told a family dinner was off when it was not. And
nothing in an emitter branches on what a rule did: whether a gathering cancels must not depend on
somebody's automation.

### 57. The lead and the ETA were never compared, and the fix is on the observation rather than the fact

`triggerMatches` decided `GatheringSoon` and `TripWithin` by **kind alone**, so a rule asking for half
an hour's notice fired on a fact emitted for a rule asking for two hours. Its own doc comment said
otherwise — it named exactly this case — which is a reminder that a comment is not a test.

The threshold is now compared against `Observations.untilSubject`: how long until the thing happens,
measured by the emitter at the moment of emitting. On the observation rather than on the fact because
it is the observer's measurement, not a property of the event, and because it lets **one** scan serve
every lead: the fact is the same, and each rule's own threshold decides whether this is its moment. A
measurement that is missing does not match, the same way an unobservable condition fails closed.

### 58. A fact's audience is who the gathering is visible to, which is not the notification fan-out

The first attempt reused `PlannerFanOut.recipients`, and the fact-source tests refused it within one
run. That list is a **notification** fan-out: it excludes the actor, which is right for "tell everyone
else it changed" and wrong for a fact, because the person a rule is about is very often the host. The
consequence was that a one-person circle emitted nothing at all, and a cancelled gathering never
reached the person who cancelled it — the single most obvious rule anybody would write.

So gathering facts use a separate `audience`: every active member for a circle-visible gathering, and
the attendees plus the host for an invite-only one. Visibility still decides, so a surprise party is
not leaked by the newest mechanism in the product. A trip fact goes to the circles the trip is
actually shared with, which is the consent itself.

One fact per person or per circle is enough, because candidate selection already picks up a subject's
personal rules alongside that circle's. A trip shared with nobody emits one fact with no circle, since
a rule about my own journey needs no audience.

The time-based half rides the same five-minute pass as everything else, and its scan is **read-only**:
the reminder query claims the gatherings it sends, so an automation scan that reused it would have
quietly eaten somebody's reminder. The fact id is the occurrence rather than the pass, so a rule fires
at the first pass inside its own lead and is `AlreadyExecuted` at every pass after — which is what
stops a day-long lead firing 288 times.


### 59. The "while driving" condition was reading an observation nobody filled

`Observations.activity` was never set on the server, so every `IsActivity` condition failed closed and
a rule carrying "while driving" could be created, listed as enabled, and never fire — the third
instance in this phase of the same shape, and the one that took longest to notice because failing
closed is also the *correct* behaviour for a condition that genuinely cannot be observed.

Nothing was missing but a read: V014 put `activity`, `activity_certainty` and `activity_at` on
`latest_locations` at Checkpoint D. The engine now reads the subject's own row once per fan-out, and
judges staleness from `activity_at` exactly as the location readers judge position staleness from
`captured_at`. Past five minutes a reading is treated as **unobserved** rather than as current: the
classifier bounds itself at 90 seconds between samples, so an older reading means the phone stopped
reporting rather than that the person stopped moving, and firing on it would be acting on something
that had already stopped being true.

This is deliberately not a new consent surface. The read is the rule subject's own row — the same row
the subject's own location screen reads — and the action's permission is still checked separately at
execution (§34).

## Settled at Checkpoint I

### 60. The two-device gate found two more unwired hooks, which is now a pattern worth naming

Checkpoint H found that the automation engine had no fact source. The gate written to prove the
engine then found that **`AutomationService.onMembershipEnded` and `PlannerService.onMemberLeft` had
no production caller either** — both written, both unit-tested, neither invoked by any route.

The visible consequence was specific and bad: somebody who left a circle kept a rule listed as
**enabled** that could never fire again, because every fact in that circle is about somebody else.
Its history filled with `WrongSubject` and the rule looked healthy. The existing backend test
asserted a `Denied` outcome and passed, because `Denied` is exactly what the wrong behaviour
produced.

Both hooks are now called from the leave and remove routes. Leaving **disables** the rule rather than
deleting it (§53), so a person who comes back finds it where they left it, and a disabled rule is not
a candidate — which is why the history now simply stops rather than accumulating refusals. The test
was rewritten to assert what somebody can actually see: the rule is still listed, it is off, and the
history ends at the run that was authorized.

Three hooks in two checkpoints, all of the same shape. The rule this phase ends with: **a method
whose only callers are tests is not wired, whatever its coverage says.**

### 61. A fact is per person, so its id is per person

The first emitter gave every recipient of a gathering fact the same `factId`. The execution key is
`(automation_id, version, fact_id)`, and a circle rule is a candidate for **every** member's fact and
skips the ones that are not about its own subject — so the first arrival recorded `WrongSubject`
under that key and the rule's own fact was then refused as already executed. The rule never ran, and
its history blamed the subject.

Only a test with more than one recipient could see this, which is why it survived 18 unit tests and
was caught by the two-device gate on its first green run. The id now carries the subject.

### 62. A check that could not be run is not a check that passed

`privacy-audit-automation.sh` counts three outcomes, not two: passed, failed, and **not proven**. The
device capture is the case that matters — an empty logcat file makes every device line read as a pass,
and a scan that reports "all clear" over a file with nothing in it is worse than no scan, because it
is believed.

It also asserts the sentinel **did** reach `automations.definition` and that at least one rule
actually ran, for the same reason the messaging audit asserts its sentinel reached `messages.body`:
before Checkpoint H there were no executions to audit at all, so every leak check would have passed
while the feature did not exist.

### 63. Activity is rendered on the marker, beside the position rather than instead of it

A member's activity is appended to the label after the freshness and the age, and spoken after the
position in the accessible description. The position is what a marker is for; "Driving" first would
read as the headline fact about a person.

Past two minutes the label says **when** rather than **what**, because an activity ages faster than a
position: somebody having been at a junction four minutes ago is useful, and their having been
"driving" four minutes ago reads as current and is nearly worthless. No reading renders nothing at
all — never `Stationary`, which is the distinction the whole model exists to protect.


## Trigger completeness at closeout

All thirteen `AutomationTrigger` types, each in exactly one state. The test applied is **does a
production caller in `src/main` ever publish the fact this trigger listens to** — not whether the
type exists, not whether a unit test can construct one.

### A — implemented, with a production emitter, and verified through that emitter (8)

| Trigger | Fact | Emitted by | Verified by |
|---|---|---|---|
| `TripStarts` | `TripStarted` | `TripService.start` | `AutomationFactSourcesTest` |
| `TripWithin(eta)` | `TripApproaching` | `TripService.update` (Active, with remaining time) | `AutomationFactSourcesTest`, `AutomationEngineTest` (threshold) |
| `TripArrives` | `TripArrived` | `TripService.update` (Arriving) | `AutomationFactSourcesTest` |
| `TripCompletes` | `TripCompleted` | `TripService.update` (Completed) | `AutomationFactSourcesTest` |
| `GatheringCancelled` | `GatheringCancelled` | `PlannerService.cancelGathering` | `AutomationFactSourcesTest`, the two-device gate, and the row gate |
| `GatheringSoon(lead)` | `GatheringStartingSoon` | `PlannerService.publishGatheringFacts`, on the five-minute pass | `AutomationFactSourcesTest`, including one case that drives the **pass** rather than the scan |
| `GatheringBegins` | `GatheringBegan` | `PlannerService.publishGatheringFacts` | `AutomationFactSourcesTest` |
| `AtTime(time, days, zone)` | `TimeReached` | `AutomationService.runDue`, on the same pass | `AutomationFlowTest` |

These are server-side triggers: the server observes the event, matches it and acts. The phone's part
is creating the rule and reading the history, and the instrumented suite covers those screens. So
"hardware-unverified" is not the right axis for the trigger mechanism, and none is claimed as B on
that basis.

### D — missing, and the plan asked for them (5)

`EntersPlace`, `LeavesPlace`, `StartsDriving`, `StopsDriving`, `BecomesActivity(kind)`.

Each is fully modelled, serialisable, matched by the engine and refused-or-accepted correctly at the
API — and **nothing anywhere publishes its fact**. The five kinds `PlaceEntered`, `PlaceLeft`,
`DrivingStarted`, `DrivingEnded`, `WalkingStarted`, `CyclingStarted` and `StationaryDetected` appear
in `src/main` only inside the enum, the `ActivityFacts` mapper and the trigger's own `factKinds`
declaration. There is no publishing call site.

They are **D rather than C**, deliberately: §9.2 of the plan lists `PlaceEntered` and `PlaceLeft` in
the fact vocabulary, and §9.3 specifies that "place triggers are evaluated on the device that owns the
place … and only the resulting `PlaceEntered` fact — a place id and a time, never a coordinate — goes
to the server". §15, "What this phase will not do", does not exclude any of them. So the phase planned
a device-to-server fact path and did not build it; calling that an intentional deferral would be
rewriting the plan after the fact.

What is missing is one endpoint and the device half that decides what to send: a consent-checked
ingest for a device-observed fact, and the classifier/geofence evaluator that produces one. The
shortcut — treating a driving summary's arrival as "started driving" — was rejected because it would
fire rules hours after the drive ended, which is worse than not firing them.

### C — intentionally deferred (0)

None. No trigger is being parked under a deferral it does not have.

### The UI invariant

The builder offers exactly seven: `TripStarts`, `TripArrives`, `TripWithin`, `GatheringSoon`,
`GatheringBegins`, `GatheringCancelled` and `AtTime`. Every one is in category A, so **nothing shown
in the UI is non-functional**. The three activity chips that used to be offered were removed at
Checkpoint H for this reason.

`TripCompletes` works and is not offered — a gap in the builder's choices, not a broken trigger, and
the opposite failure from the one that matters.

The **wire** still accepts all thirteen, which is deliberate: the device client that will emit those
facts has to be able to create rules for them, and refusing them at the API would have to be undone
in the same commit that adds the ingest. A rule carrying an unfireable trigger can therefore still be
created by a direct API call; it simply never fires, and nothing in the product offers to make one.

## Open after Checkpoint I

- **Three device checks are outstanding, and the phone is why.** The instrumented suite passed in
  full — 163 tests on a Xiaomi 24117RN76G over Wi-Fi, 397 seconds, nothing failed — and then MIUI
  switched wireless debugging off. What that leaves unproven: the **device half of the privacy
  audit** (the scan reports it as NOT PROVEN rather than clean, decision 62), the **offline gate**,
  and the **battery measurement**. None is claimed here. The server half of the privacy audit is
  clean, and the two-device automation gate is 19/19.
- **Battery is still unmeasured.** Classification runs inside the existing foreground service on
  samples it already had, so the expected cost is arithmetic per sample and no additional wake-ups —
  but expected is not measured, and the brief is explicit that battery-friendly behaviour is not to
  be claimed without a measurement. Activity rendering changed nothing about collection, so the
  measurement is the same one the phase has owed since Checkpoint D.
- **The automation actions are not yet replayed against rows.** Checkpoint F created the
  `automations` table, so the replay is now possible and simply has not been written.
  `CircleAuthorityParityTest` carries a test whose only job is to date that gap and fail if somebody
  closes it without doing the work.
- **This app has no source of member display names.** It blocks three things now: the automation
  builder offers no member picker (decision 42), the create-gathering screen offers no invitations
  (decision 50), and a member marker is labelled with an account id rather than a name — which the
  activity line sits next to and makes more obviously wrong, not less. The honest fix is a name
  source, and it is a feature rather than a label.
- **Device-originated facts have no ingest path.** `DrivingStarted`, `DrivingEnded`,
  `WalkingStarted`, `CyclingStarted`, `StationaryDetected`, `PlaceEntered` and `PlaceLeft` are all
  observed on the phone — place evaluation deliberately so, since a place's coordinate never leaves
  the device that owns it. The server has no endpoint that accepts one, so those seven triggers are
  still rules that cannot fire, and the builder does not offer the three it used to. Not wired here
  because the honest version is a consent-checked ingest endpoint plus the device half that decides
  what is worth sending; a shortcut — a driving summary's arrival standing in for "started driving",
  hours after the drive ended — would fire rules at the wrong moment, which is worse than not firing
  them.
- **A recurring gathering's occurrences are not expanded for facts.** The scan matches the reminder
  query's `recur_freq IS NULL`, so a weekly dinner emits nothing. Stated rather than approximated,
  because "the first occurrence only" would look like it worked.
- **A circle that expires does not disable its rules.** Leaving and being removed now do (decision
  60); an expired circle does not, because expiry ends the circle rather than one membership. Those
  rules are refused at the authorization step and recorded as `Denied`, which is correct but is a
  refusal rather than an off switch. Named so the asymmetry is a decision rather than an oversight.
- **The passkey hardware gate.** Nothing in Checkpoint B could be proven on the phone, because every
  path ends at a credential provider that must fetch asset links over HTTPS from a host that does not
  exist. That is owner-run and unchanged; what Checkpoint B adds is that the exact values are now
  computed and testable rather than guessed.

## Gap C closed — the device-observed fact path

The five triggers in category D had no producer. This is the path that was missing, end to end:

```
device observation      activity classifier (existing) | PlaceGeofence (new, shared)
  -> transitions        LocationCloudService.transitions | PlaceGeofenceWatcher.transitions
  -> DeviceFactPublisher
  -> POST /v1/facts
  -> AutomationService.onDeviceFact   (fan-out over Active memberships)
  -> onFact -> engine -> authorization re-check -> execution row
```

Four decisions in it are load-bearing and would look arbitrary without the reasoning.

### `DeviceFactKinds` is an allowlist, and it is exclusive

A device may publish `DrivingStarted`, `DrivingEnded`, `WalkingStarted`, `CyclingStarted`,
`StationaryDetected`, `PlaceEntered` and `PlaceLeft`. It is refused `TripStarted`, `TripApproaching`,
`TripArrived`, `TripCompleted`, `GatheringStartingSoon`, `GatheringCancelled`, `GatheringBegan` and
`TimeReached`, which the server derives from state it already holds.

Accepting the whole `FactKind` enum was one line shorter and would have been a forgery surface: a
phone could tell somebody else's rule that a trip had ended, and "tell me when she arrives" is exactly
the rule worth forging. `DeviceFactRoutesTest` asserts a 403 per refused kind rather than trusting the
reading of one branch.

### The subject is the session's, never the body's

There is no `subject` field in `PublishFactRequest`. A device that could name its own subject could
fire rules about where somebody else is, which is the whole product in reverse.

### The server expands over circles, and only Active ones

There is no `circleId` field either. `AutomationStore.candidates` matches a circle's rules only when
told the circle, so something had to turn "Ali started driving" into "evaluate Ali's rules, and the
rules in each circle Ali is in". Doing it on the device would mean the device enumerating its own
memberships and trusting its own list — and a device that chose which circles its movements reached
could quietly withhold itself from one. Membership is server authority.

Invited, Pending and Suspended are not consent. A rule in a circle somebody has been *asked* to join
must not fire on their movements before they join, and there is a test for exactly that.

The same `factId` reaches several circles, which is safe because the execution primary key is
`(automation_id, version, fact_id)`: each rule still runs at most once per observation.

### No platform geofencing, and no second location system

`GeofencingClient` was considered and rejected. It re-registers fences on every saved-place edit, it
reports transitions through a broadcast the app cannot authenticate against a session, and on this
project's own target phone MIUI drops its registrations. More decisively, it would be a second
location system — the thing this architecture forbids — and would cost again what the measured one
already costs.

`PlaceGeofence` is pure shared logic over the existing stream, whose cost was measured at closeout:
condition C, `ForegroundUse` collection, about **0.82 mAh/h** of the app's own against **0.33 mAh/h**
for the app in front doing nothing. The evaluator adds arithmetic per sample and no wake-ups.

Hysteresis is the whole difficulty and is why there are two radii (120 m in, 220 m out) plus a refusal
to judge a fix whose own accuracy exceeds the band. Without it GPS wander produces the "it told me Dad
arrived home fourteen times" failure. A dwell requirement was deliberately **not** added: it delays
every arrival by its length, and the two radii already remove the storm. `PlaceGeofenceTest` proves
the negative cases — a 150/130/180/125 m drift inside an occupied place yields no transition at all,
which a single-radius evaluator fails.

Occupancy is **not** persisted across process death, so a cold start adopts its first state silently
and the first crossing reported is one the phone witnessed. Reconstructing it would let a phone killed
at home and launched at work announce a departure it never saw, and a person reading "Dad left home"
cannot tell that it was inferred.

### What is still not done

The five triggers remain **hidden in the builder**. The UI invariant in this ADR says a trigger is
offered only when it has a real production caller, and "the caller now exists in `src/main`" is not the
same as "a fact crossed this path on a phone". They are exposed when the device gate says so, not
before — which is the same discipline that kept the three activity chips out at Checkpoint H.
