# Cirava — Testing

How to run Cirava's tests and read their results honestly. The philosophy is in
`ARCHITECTURE.md`; this is the procedure.

## The one rule

**Never treat a Gradle exit code as proof that device tests ran.** Read the result XML.

- Unit tests: `app/build/test-results/testDebugUnitTest/*.xml`
- Instrumented tests: `app/build/outputs/androidTest-results/connected/debug/TEST-*.xml`

Check `tests="N"`, `skipped="0"`, `failures="0"`, `errors="0"`. A suite that reports
zero tests, or a `<failure>` with an empty body, is not a pass — it is a harness that
never got a result.

A related trap: `./gradlew ... | tail` returns `tail`'s exit code, not Gradle's. Capture
Gradle's status directly (`./gradlew ... > log; echo $?`).

## Unit tests (JVM)

```
./gradlew :shared:test :app:testDebugUnitTest
```

Two JVM suites since Phase 11a. `:shared:test` (221) holds the model, state-machine,
policy and authorization tests that moved with the code, plus `AuthorizationGoldenTest`:
the golden table in `shared/src/testFixtures` — every `Action` covered, one case per
rule — asserted against the evaluator, with a stable fingerprint of all decisions that
the backend's tests assert too (ADR 0031). `:app:testDebugUnitTest` (235) keeps the
service, adapter, codec, repository and ViewModel tests. `:shared:check` also runs
`verifyPortable`, which fails on any platform, DI, transport or database import in the
shared sources. Read both suites' XML under `*/build/test-results/`.

Fast, no device. Domain logic (`domain/`), palette contrast guards, and any ViewModel
logic live here.

## Backend tests (JVM + Docker)

```
./gradlew :backend:test
```

Integration tests, not unit tests: `TestInfra` starts one PostgreSQL 17 + PostGIS 3.5
container and one Redis 8 container per test JVM (Testcontainers), provisions them with
the same `infra/local/postgres-init/01-roles.sql` the local stack uses, migrates as
`cirava_migrator` and connects the pool as `cirava_app` — so every test also exercises
the least-privilege grants. Docker Desktop must be running; without it the suite fails
(it never skips). The first run pulls ~240 MB of images; later runs start in seconds.

Suites (72 tests, ADR 0032 §9 and ADR 0033): `EmailSignInFlowTest` (account bootstrap,
enumeration-safe start, single-use device-bound attempt-limited codes, expiry, refresh
rotation with leeway and reuse detection, device mismatch, token expiry, the device
list and revocation, bearer refusals, the audit trail, per-address limits),
`PasskeyFlowTest` (creation options, enrolment + sign-in with a real WebAuthn
authenticator model, counter update, consumed / expired / foreign challenges, tampered
assertion, unknown credential, wrong origin, rename / remove, asset links),
`AccountLifecycleTest` (deletion grace and purge cascade, cancellation by signing in,
lock state, no forbidden columns at rest), plus the 11b suites: `MigrationsTest` (clean/no-op migrate, tampered checksum
refused, PostGIS geodesic distance, constraints, indexes, role privileges),
`OutboxTest` (atomicity, ordering, backoff/dead-letter, lease, abandoned-lease
recovery, 120 events × 4 concurrent dispatchers delivered exactly once),
`IdempotencyTest` (store state machine, 16 concurrent claims → one owner, HTTP helper
end to end), `RateLimitTest` (limit, TTL, hashing, dead-Redis fail-closed/open, 429 over
HTTP, forwarded-address trust), `ApiContractTest` (health, degraded readiness, the
envelope on every failure status, request ids, headers), `BackendConfigTest` (every
production refusal, redaction), `TelemetryRedactionTest`, `AuthorizationParityTest`
(the shared golden table on the backend classpath). Time is a `MutableClock`; there
are no sleeps. Read `backend/build/test-results/test/*.xml`.

Local end-to-end check (not a test — evidence for the phase report):
`docker compose -f infra/local/docker-compose.yml up -d`, `./gradlew :backend:installDist`,
run `com.cirava.backend.ApplicationKt` from `backend/build/install/backend/lib/*`, then
`/health/ready` → 200 with both components ok, `/v1/meta` → `{"api":"v1",…}`, an
unknown route → the `NotFound` envelope, and Jaeger (`http://127.0.0.1:16686`,
`/api/v3/operations?service=cirava-backend`) lists the routes. From the Xiaomi on the
same Wi-Fi, `adb shell "printf 'GET /v1/meta HTTP/1.0\r\n\r\n' | toybox nc <pc-lan-ip> 8080"`
appears in the backend's call log — the LAN path the device suites will use from 11c.

Identity coverage (`domain/identity`, `data/identity`, `core/security`,
`core/navigation`): expiry boundaries against a fixed clock, every session state ×
onboarding flag through `RouteResolver`, the codec's failure paths (empty, truncated,
trailing bytes, bad version, bad enum, invariant violation → all `Corrupt`),
`LocalIdentityRepository` failing closed on `Corrupt` and `KeyUnavailable`, sign-out
without a successful read, `beginSignIn` reporting `NoBackend`, and the `Secret`
guarantee that a printed `StoredSession` never contains its token.

## Circle tests

JVM: the exhaustive membership (49 pairs) and invitation (36 pairs) transition tables;
`CircleLifecyclePolicy` at the expiry boundary; the `PermissionEvaluator` rule table,
denial-first (non-member, removed member, expired circle, self-promotion, admin doing
owner-only work, removing the owner, sole owner leaving, wrong-circle resource, and the
structural assertion that no location action exists); the services over the real
in-memory repository: replay, theft, expiry, revocation, self-acceptance, link-join
confirmation, removal revoking access on the next evaluation, one-owner transfer,
temporary expiry reconciliation, and events naming actor and time without the token.

Instrumented (`CircleFlowTest`): the real ViewModel, local services, evaluator and
repository driven through the real screens on the Xiaomi over `LocalCircleCommands`.
Only identity is a test double (`testing/TestIdentity`). Covers create → detail as
owner with the evaluator's reasons rendered, temporary circle ending, the invitation
screen (create link, cancel), disabled create until the name is valid, dissolve, and
the honest "what is shared" area.

Phase 11d adds, on the JVM, `CachedCircleRepositoryTest` (codec round trip incl.
tokens and events, corrupt → empty, server views replacing local state, events
announced once, tokens surviving a sync, clear) and `BackendCircleCommandsTest`
(every server refusal mapped to its `CircleError`, offline never touching the cache,
invitation links built and parsed, joining); and on the phone
`CircleBackendDeviceTest`: two full client stacks (identity + cache + commands) on
the Xiaomi sharing one circle through the LAN backend — create, link, join, the
inviter's sync seeing the pending member and confirming, the joiner's sync seeing
everyone and the event pipeline hearing `MemberConfirmed`, a spent link refused by
the server, leave, dissolve. Skipped and said so without `CIRAVA_BACKEND_BASE_URL`.

Backend: `CircleAuthorityParityTest` (every circle golden case from database rows)
and `CircleFlowTest` (three accounts over HTTP: idempotent creation, a link race won
by exactly one of two concurrent accepts, targeted invitations, roles, one-owner
transfer, leave / remove / dissolve with the full event list, expiry on the server's
clock, an account deletion leaving the circle's history intact).

## Push tests (Phase 11e, ADR 0036)

Backend: `PushFlowTest` over HTTP — a token registered and validated per session, a
circle event waking exactly the phones the circle concerns (the creator's tablet too,
the invited person from the moment of the invitation, never a stranger; the decliner and
the leaver named so their other phones hear it, then never again), an identifiers-only
wake-up, a dead token forgotten, an unavailable platform retried by the outbox with the
same event id, a signed-out or revoked session never woken, a token moving to a new
session. `FcmPushSenderTest` against a scripted Google: the RS256 assertion verified with
the account's public key, one bearer token reused until near expiry, a data-only high-
priority message carrying exactly the wake-up, every platform answer mapped (dead /
unavailable / sent, a rejected bearer re-granted). `BrevoEmailProviderTest`: the request
Brevo expects and every refusal honest. `OutboxTest` gained the after-commit nudge (once
per append, never after a rollback, nothing without an event), the inline pass delivering
before the appending call returns, and a kick waking an hour-long poll.

App JVM: `PushGatewayTest` — registration following the session and the token and
re-registering on either change, backoff while offline, a refusal / a platform failure /
no backend / no Firebase settings each reported as what it is, a wake-up being one refresh
then announced, the messaging service accepting only a well-formed payload, the account
line never carrying a token.

Device: `PushDeviceTest` — two full client stacks on the Xiaomi against the LAN backend:
Ben's gateway registers his address for the session; Ben joins Ana's circle by link and
Ana confirms him; the backend's fan-out records the exact wake-up it would have handed to
FCM (`GET /v1/_local/push?token=`, local profile only); that wake-up goes through the real
`CiravaMessagingService.parse` and `PushGateway.deliver`, and Ben's cache and event
pipeline learn he is a member without the app having been opened; after Ben signs out his
address is never woken again. What it cannot prove is FCM's own radio; that needs the
Firebase project and is verified on the hosted environment (`infra/cloud/README.md`).

**Cadence of the device gate.** A full run makes twelve email-code sign-ins from the phone
(identity 5, circles 2, push 2, location 3) against the backend's per-client limit of
`/v1/auth/email/start` calls in ten minutes — ten in production, which the limiter would
trip inside a single run. The limit is configuration (`CIRAVA_AUTH_EMAIL_STARTS_PER_CLIENT`,
refused above 10 in hosted profiles); the LAN developer backend runs 40, and the gate
still spaces its three runs ten minutes apart. A `Failed(reason=RateLimited)` in a device
run means the backend was started without it.

## Load baseline (Phase 11)

`./gradlew :backend:loadBaseline` (`backend/src/test/.../load/LoadBaseline.kt`, JUnit tag
`load`, never part of `test`) starts the real Netty engine over Testcontainers PostGIS and
Redis, signs in N virtual users — each with its own forwarded address, `behindTls=true`,
so the rate limiters see distinct clients as they would behind the platform's proxy — and
runs a read-heavy mix (circle list and detail, account, sessions, rename, refresh, push
registration) with a think time between requests. The gate is zero failed requests; the
latencies are written to `docs/ops/load-baseline.md` as the number a later change is
compared against on the same machine. The client is OkHttp, as on the phone: Ktor's CIO
client opened one socket per request here and exhausted Windows' ephemeral ports within a
minute (`BindException`), which looked like a 15 % server failure rate until the TIME_WAIT
count gave it away. Knobs: `-Dcirava.load.vus`, `-Dcirava.load.seconds`, `-Dcirava.load.thinkMillis`.

## Restore drill

Done once for Phase 11 against the local stack: `pg_dump --format=custom` of `cirava`,
`pg_restore` into a fresh `cirava_drill`, row counts matching, then
`CIRAVA_DB_JDBC_URL=…/cirava_drill backend migrate` reporting `migrated=0`. The hosted
drill is the same steps against a Neon branch (`infra/cloud/README.md`).

## Location cloud tests (Phase 12)

Shared: `RemoteLocationUploadPolicyTest` — time and distance together per movement class,
staleness overriding, safety never slowed, approximate never fast, offline never
publishing, older never resent, coalescing, the power policy's plans, the publication
rules' bounds, monotonic acceptance and freshness from capture.

Backend: `LocationFlowTest` over HTTP against real PostGIS — consent opens exactly one
pair in one circle and only the granter ends it, temporary grants expire on the server's
clock and are refused outside 1 min–30 days, publishes are validated per point with a
reason (future, too old, out of range, accuracy), ordered by capture (a late older point
never moves anyone back), a retried batch applied nowhere twice, mocked and approximate
kept, the trail spaced and bounded and retained, leaving/removal/dissolution ending
visibility without touching the grant, stopping and a session's end withdrawing the
point, the snapshot's version for polling, no route by account id, deletion, an audit
without a coordinate column. `RealtimeFlowTest` over a real WebSocket — token in the
first frame, a publish reaching the entitled viewer only, revocation as a frame that
silences the stream, anonymous / foreign-circle / replaced connections refused and
audited, a session's end closing the stream with its reason. `CircleAuthorityParityTest`
now runs the seven `ViewLocation` golden cases from rows.

App JVM: `RemoteLocationRepositoryTest` (snapshot replaces, event only when newer, ended
visibility drops now and blocks frames in flight, forget, account scoping, encrypted-store
round trip with etag, freshness from capture) and `LocationCloudServiceTest` (nothing
published until switch + server grant, rising sequence, OS-bounded precision, offline
keeps one point and sends it on return, rejected not counted, stop withdraws, sign-out
stops and resets and clears). Note for these: `advanceUntilIdle()` drains only foreground
tasks in kotlinx-coroutines-test 1.9 — `runCurrent()` runs the background-scope work.

Device (Xiaomi, LAN backend): `LocationCloudDeviceTest` — three full client stacks; A's
real provider feeds A's real `LocationCloudService`; B's real WebSocket delivers A's point
into B's cache as Live; C sees `NotAuthorized`; revocation drops B's marker before A's
next point, which reaches nobody; Stop withdraws the server point.
`ContinuousSharingDeviceTest` — the service refuses to start from the background, starts
from a visible app with its notification within seconds, keeps the engine collecting with
the app in the background, and Stop from the notification ends it.
`LocationProviderBenchmark` — run on purpose (`-e benchmark true`), results in
`docs/ops/location-provider-benchmark.md`. All three need a visible activity: without one
Android hands the process no fixes at all.

Load: `./gradlew :backend:locationLoadBaseline` — families publishing at mixed cadences,
polling every 10 s, half streaming; zero failed requests and ≥ 99 % of expected frames
delivered (a point rejected inside a 200 counts as a failure); numbers in
`docs/ops/location-load-baseline.md`. The harness runs the server on the wall clock
(`MutableClock.followSystem()`) because real captures are validated against it.

## Location tests

JVM (`domain/location`, `domain/location/share`, `data/location`, `features/location`):
`Coordinate` rejects NaN/∞/out-of-range without clamping and never prints itself;
`LocationSample` rejects capture-after-receipt, non-positive accuracy, negative speed
and bearings outside [0, 360); `TimestampPolicy` derives capture from the monotonic
delta, rejects future fixes and flags wall-clock skew; `SamplingPolicy` — Idle plans
nothing, approximate never asks for more than precise, power saver only stretches;
`LocationTelemetry` holds no coordinate; `LocationTruth` precedence (no permission >
services off > phase), last-known handling, freshness ageing with the clock and the
guarantee that a stale reading is never Live; `LocationCopy` — ages never round to
"just now", no text ever contains the coordinate; `DeviceLocationRepository` over a fake
source — exactly one registration while allowed, none without permission or services,
release on stop, `PermissionLost` drops the mode, provider events change the phase;
`ViewLocationEvaluationTest` — every one of the nine conditions removed in turn;
`LocationShareGrantTest` and `LocationSharingServiceTest` — expiry at the boundary,
revocation only by the granter, removal/leaving/dissolution ending visibility without
touching the grant, and the two live answers as exact mirrors.

Note for `runTest`: a coroutine scope handed to production code must run on the test
scheduler as *foreground* work (`CoroutineScope(StandardTestDispatcher(testScheduler))`).
`backgroundScope` tasks are not run by `advanceUntilIdle` once the foreground is idle,
which looked like "the engine never registered" until it was understood.

Instrumented (`AndroidLocationDataSourceTest`, `LocationScreenStateTest`): these tests
**grant themselves nothing**. They read the device's real permission and location
switch, assert the data source and the screen report exactly that, and then exercise
whichever branch the configuration allows — so the same classes are run four times,
with the configuration set from `adb` between runs:

```
# 1. precise (full suite)
adb shell pm grant com.cirava.app android.permission.ACCESS_FINE_LOCATION
adb shell pm grant com.cirava.app android.permission.ACCESS_COARSE_LOCATION
# 2. approximate only
adb shell pm revoke com.cirava.app android.permission.ACCESS_FINE_LOCATION
# 3. denied (revoking kills the app process; that is expected)
adb shell pm revoke com.cirava.app android.permission.ACCESS_COARSE_LOCATION
# 4. location services off (restore with true afterwards)
adb shell cmd location set-location-enabled false
```

Each test prints a `CIRAVA-LOCATION …` line to logcat naming the branch it ran, so a
run's log shows which configuration was actually exercised. The screen test also
writes a screenshot of the state it reached to the app's private `files/shots/`
(pull with `adb exec-out run-as com.cirava.app cat files/shots/<name>.png`, then delete —
they contain the device's real position).

Two facts observed on the Xiaomi that shape these tests:

- **An instrumentation process with no visible activity is a background app.** The data
  source test received no fix in 90 s while the screen test, with a foreground
  activity, received one within seconds of the same run. Android's background location
  limits apply, so the data-source test asserts release and sample honesty but does not
  require delivery; delivery is proven by the screen test.
- **Approximate-only apps receive coarsened, throttled fixes.** One run delivered a
  2000 m-accuracy sample whose `capturedAt` was 4 min 17 s before `receivedAt` — exactly
  the case `capturedAt`/`receivedAt` exist for. Tests under approximate do not wait for a
  fix.

Listener hygiene is checked outside the tests too: `adb shell dumpsys location` lists
every `+registration`/`-registration` for `com.cirava.app`; the counts must match after
a run.

## Map and place tests

JVM: `Place` invariants (name trimmed and bounded, address bounded, timestamps ordered,
coordinate redacted from `toString`), `PlaceVisibility` (owner only), `PlaceService`
over an in-memory repository (create/rename/move/delete, another person changes
nothing, a refusing store is reported as `StorageUnavailable`), `StoredPlacesCodec`
(round trip; empty, truncated, trailing, wrong version, unknown ordinal, impossible
count, domain invariant, duplicate id → all corrupt), `MapPresenter` (no own marker
without a coordinate; freshness/mode/radius copied never inferred; stale never labelled
like live; last-known keeps saying so; member marker only with an `Allowed` decision, a
coordinate and a non-stale reading; initial viewport never fabricated), and
`PlaceSearchCoordinator` against a fake provider (minimum length, debounce into one
request, dedup, one session across autocomplete + details then dropped, cancel sends
nothing, bias coarsened, named errors, the production binding says NotConfigured).

Instrumented: `KeystorePlaceRepositoryTest` runs against the real Keystore — save then
read from a **new instance**, ciphertext contains no plaintext, other-owner
invisibility, delete/overwrite atomicity (no `.tmp` left), single-bit tamper → `Corrupt`
→ writes refused → bytes untouched → `reset` recovers, truncation → `Corrupt`, empty
store is `Ready`. `MapScreenStateTest` drives the real stack through the real screens:
the build's real map availability is asserted (no key → "Map isn't configured on this
build"), the own-location card mirrors the location screen, "Show my location" →
position → "Save here as a place" → name → detail → rename → a fresh repository
instance reads the renamed place → delete → the list is empty; the places list says
search is unavailable; a **test-only** `MemberLocationSource` with one granted and one
denied entry proves the denied one never appears.

**Process death:** the repository holds nothing in memory that a new instance does not
reload from disk and the Keystore, and the test reads through a new instance — that is
the same path a relaunch takes. A literal `am force-stop` between write and read was
not scripted (the test cleans up after itself); the Keystore key's survival across
process death is the same property Phase 3's session store relies on.

### Phase 13 — production map and places

JVM: `MapCameraPolicyTest` (manual never overridden; follow → device, members, first
place, world; fit frames people not places and refuses a tight cluster; focus falls back;
span), `MapPresenterTest` additions (`hidden` is the complement of the drawn people, each
with one reason, never a coordinate; a transient problem is not a per-person reason),
`MapStateAssemblerTest` (a circle scope keeps only the people the server listed for that
circle; a stale scope falls back; hidden excludes the viewer; a problem dates the picture
with the exact sentence; nothing-confirmed-yet and silence; camera obeys the person and a
gone selection is dropped), `PlaceTest` / `PlaceServiceTest` / `StoredPlacesCodecTest`
additions (provider ref exactly with the Google source; one Home/School/Work per owner,
`setKind` refused while another holds it; layout 2 round trip, a byte-for-byte layout-1
record still read, unknown kind ordinal corrupt), `PlaceSearchViewModelTest` over a fake
provider (three keystrokes → one autocomplete after the debounce, no bias without a
position, one details on selection, the saved place keeps the confirmed name, kind,
address, coordinate and provider id, a second Home refused with the first one's name and
nothing stored, cancel sends nothing, the unavailable binding reported and never asked),
`GooglePlacesDataSourceTest` (status codes → named errors with no provider text; the
four-field mask).

Instrumented, **without a key**: `MapScreenStateTest` (the no-key state; the people
section says no service on a backend-less stack; the test-only granted/denied source),
`PlaceSearchScreenTest` (a test-only host on the real Compose runtime: results with
Google's attribution, selection shows details and kinds, save returns the confirmed
kind, every error has words, the unconfigured screen offers the map).

### Live integration tests (real credentials, run by hand)

Three tests talk to the real providers. Each **skips itself** when its credential is
absent, so the ordinary suites and the device gate are unaffected; each is named in the
gate report that runs it.

| Test | Needs | Proves | Cost per run |
|---|---|---|---|
| `MapLiveRenderTest` (androidTest) | `MAPS_API_KEY` in `local.properties` | The Maps SDK reaches `onMapLoaded` — its own statement that tiles finished rendering with an accepted key — and the loading cover clears; then a **real swipe** takes the camera to Manual/Keep, data does not take it back, and Recenter returns to Follow | one map load |
| `GooglePlacesLiveTest` (androidTest) | same key | Autocomplete and details against real Google Places through `GooglePlacesDataSource`, reduced to Cirava's four fields | 1 autocomplete + 1 details, one session |
| `BrevoLiveTest` (`./gradlew :backend:brevoLive`, tag `live`, excluded from `:backend:test`) | `CIRAVA_EMAIL_API_KEY`, `CIRAVA_EMAIL_FROM_ADDRESS`, `CIRAVA_TEST_INBOX` (from `infra/local/local.env`) | The sender is an active verified Brevo sender; the production sign-in template is accepted by Brevo and reported `delivered` in Brevo's event log; the wording carries the code's lifetime and single use and **no** token, session, challenge id or URL | one real email |

None of them print a key, an address, a coordinate or the digits — only statuses, counts
and lengths. `BrevoLiveTest`'s digits are random and belong to no challenge, so that
message cannot sign anyone in: it tests deliverability and wording, not authentication.

**Why `onMapLoaded` and not a screenshot:** the map and search screens set `FLAG_SECURE`,
so `adb exec-out screencap` returns black, and Compose's `captureToImage` does not contain
the vendor's tile surface. The callback is the stronger evidence: an unauthorised key
never loads and logs an authorisation failure instead.

**Hardware validation that needs a key** (owner creates it, `infra/local/README.md`):
tiles render; this device's marker and an authorised member's marker on the canvas;
Recenter / Everyone / tap-a-person camera behaviour and that panning is never
overridden; a real suggestion → details → save as School; loss of network while the
map is open (the note dates the picture, markers stay). Until then those are compiled,
unit-tested where pure, and **not hardware-verified** — say so.

Text-field tests: `performTextInput` inserts at the field's current cursor, which for a
pre-filled field is the start. Clear first (`performTextClearance()`), then type.

## Notification tests

JVM: `NotificationPolicyTest` — the table, refusal first (muted category with security
unmutable; duplicate inside and outside the window, distinct kinds never collapsing;
informational → in-app; foreground → in-app, security suppressed; quiet hours
deferring, crossing midnight, per-day, per-zone; over budget folding into the group
while Important bypasses; group keys; ledger retention; determinism; event invariants).
`NotificationContractsTest` — target codec round trip and garbage, category → target,
priority → channel, **every template rendered and asserted free of names, ids, places,
tokens**, preferences codec round trip and malformed fallbacks.
`NotificationServiceTest` — the pipeline over the real circle services and a recording
delivery: my own actions never notify me; invitation, join (managers only), removal,
sharing granted/revoked, dissolution once per member; foreground → in-app line; muted
→ suppressed with reason; quiet hours hold and the foreground flushes in-app; the
sixth routine update folds; session expiry notifies in the background and not in the
foreground; sign-out is not an event; a tapped circle target is re-authorized now
(Navigate → Unavailable after removal → RequiresSignIn after sign-out).

Instrumented: `AndroidNotificationDeliveryTest` against the real `NotificationManager`
— three channels with the right importance, permission reported honestly, a posted
notification's title/text, `VISIBILITY_PRIVATE`, public version free of the circle
name, group key, channel, content intent present and no `cirava.*` extras on the
notification itself; a second line creating one group summary; security on its own
channel. `NotificationFlowTest` through the real screens — foreground grant → banner →
"Open" → location screen; background invitation → real system notification (or none
when denied); tapped circle target opens the circle then shows "This isn't available
to you any more" after removal; the settings screen shows the real permission state
and its switches change the preferences; the production `MainActivity` launched with a
target while signed out lands on sign-in without crashing. Run the two classes under
both permission states:

```
adb shell pm grant  com.cirava.app android.permission.POST_NOTIFICATIONS
adb shell pm revoke com.cirava.app android.permission.POST_NOTIFICATIONS
```

Two things learned on the Xiaomi: `notify()` lands asynchronously — assert after a
bounded poll, never immediately; and a `StateFlow` written from a background thread
and collected directly by composition resumes the collector *inline on that thread*
under the test rule's unconfined effect dispatcher ("The current thread must have a
looper") — re-share such flows through a ViewModel `stateIn` so composition reads on
the main thread.

## Safety tests

JVM: `SafetyStateMachineTest` — both transition tables exhaustively (every pair),
the inclusive deadline boundary (one millisecond before is running, the instant is
missed, a day later still missed once), ended sessions never re-evaluated, remaining
time never negative, every record invariant (terminal fields, a miss observed before
its deadline, blank or over-long notes and labels, self-acknowledgement, duplicate
acknowledgement, the subject in the audience), retention (open kept, old dropped, a
session kept while its alert is open, newest-first cap). `SafetyAuthorizationTest` —
subject vs owner/admin/member for every action, removed/expired/suspended/invited/
pending/left, stranger, ended circle, cross-circle and wrong-resource rejection, and
that a safety allow never unlocks `ViewLocation`. `SafetyServiceTest` — over the real
circle services: start (audience recorded, event appended), one running session per
person, denials and bounds, "I'm okay" completing / cancelling / refusing twice, a
deadline recorded once whether evaluated 1 ms or 9 hours late and never twice, reads
and the foreground evaluating deadlines, a late "I'm okay" resolving the alert without
rewriting the missed session, help idempotence, acknowledgement rules, visibility by
audience circle only, and an untrusted store refusing to record. `SafetyEventAdapterTest`
— the addressing table and the model's refusal of any other `Urgent`.
Hardening (2026-09-16): `SafetyAuthorizationTest` asserts the own-record rule for every
membership state and ended circle; `SafetyServiceTest` covers a subject who left, was removed,
or whose circle ended (closing their own record, denied to everyone else), exact alert
targeting with two open alerts (only the named one resolves; a repeat is refused with no second
event), a failed miss+alert write recording and announcing nothing until the next evaluation
succeeds once, and a Missed session without an alert repaired once. `SafetyScreenStateTest`
(instrumented, state-driven) covers the help dialog whose audience disappears (unavailable
state, no crash) and the start form keeping the chosen circle across list re-emissions and
clearing it explicitly when it disappears. `SafetyFlowTest` gains two-alert exact targeting
and a removed subject closing their alert; `KeystoreSafetyRepositoryTest` the atomic pair write.

`NotificationPolicyTest` and `NotificationServiceTest` gain the Urgent rules and the
whole pipeline (help request → safety channel → alert target; my own check-in tells me
nothing; the miss tells me once; acknowledgement reaches the subject; the tapped alert
re-authorized after removal and sign-out). `StoredSafetyCodecTest` — round trips,
version, truncation, trailing bytes, flipped bytes, duplicate ids, preferences codec.

Instrumented: `KeystoreSafetyRepositoryTest` — real Keystore and file system: survives
a new instance, nothing readable on disk (note, label, ids), empty store, overwrite,
tamper → `Corrupt` → writes refused → evidence untouched → reset recovers, retention on
write and load. `SafetyFlowTest` through the real screens with a `MutableClock`: no
circle → the explanation; a journey check-in started from the form, shown running with
"Ends in 1 h", the calm line on Circles, completed by "I'm okay" (no notification to
me); a 30-minute check-in whose deadline the test clock passes and the foreground
ticker finds within a second (alert raised, in-app line "Your check-in time passed",
late "I'm okay" resolves the alert and the session stays missed); someone else's help
request in the background → a real `cirava.safety` notification with the private lock-
screen text (or none when denied), tapped → re-authorized alert → acknowledged →
unavailable after removal; the two-step help dialog; the corrupt-store state and reset;
settings persisting. Run `SafetyFlowTest` under both permission states, as the
notification classes are.

## Driving tests

JVM: `DrivingEvidencePolicyTest` — the movement buckets at their exact edges; what a
sample can support (live/precise/unmocked/with speed; the same sample going stale as
the clock moves); every policy case: no signals, high speed + stale, mocked, no speed,
approximate (Possible at most, Unknown when still), stationary/walking, sustained,
elevated under and exactly at 60 s, a gap or a non-elevated sample breaking the run,
conflicting signals (the latest decides), user-started never upgraded by evidence,
determinism, parameters. `DrivingStateMachineTest` — the exhaustive transition table,
invariants, elapsed time, abandonment exactly at `idleAfter` past start / evidence /
interaction, grants by the clock, retention. `DrivingAuthorizationTest` — the
`ViewDriving` matrix: owner/admin/member with and without a grant, expired/revoked
reasons, another circle's or person's grant, self, stranger, removed/expired viewer,
target who left, dissolved and expired circles, and that neither grant unlocks the
other. `DrivingServiceTest` — start/end/repeat end/nobody else; abandonment once with
its end at the deadline; fixes read as evidence only while active, summarised, window
cleared at the end; stale/mocked/approximate counted but never usable; interactions
counted only during a session, only with the preference on, the collector existing
exactly then (start twice never attaches twice; abandonment detaches); sharing as a
grant the evaluator checks, one circle at a time, revoked on switch, audience empty
once the subject is no longer an active member; an untrusted store. `NotificationServiceTest`
— driving reaches only the shared circle, not other circles, not the subject, not after
revocation, muted by the switch; `NotificationContractsTest` — templates leak-free,
target, channel, public text, prefs codec v3 with v1/v2 compatibility.
`StoredDrivingCodecTest` — round trips, no position/speed in the layout, corruption.

Instrumented: `KeystoreDrivingRepositoryTest` — real Keystore: survives a new
instance, nothing readable on disk, empty store, tamper → Corrupt → writes refused →
reset, retention. `AndroidDeviceInteractionSourceTest` — two collectors register two
receivers and cancelling leaves none; `input keyevent KEYCODE_SLEEP / KEYCODE_WAKEUP`
from the test yields exactly one `ScreenOn` (no human touches the phone).
`DrivingFlowTest` through the real screens with a hand-driven evidence engine and a
`MutableClock`: the idle read-out; start → on → a minute at vehicle speed →
"stayed high for over a minute" → stale → "too old to say anything about now" → the
Circles line → end → Recent, with no notification to me and an empty window; mocked
and approximate fixes never a claim; sharing making someone else's session a line for
me and private silencing it; settings persisting and explaining; the corrupt store.
Run `DrivingFlowTest` under both notification permission states.

Two things learned on the Xiaomi: a tap injected right after a fresh test activity,
when one test follows another, is occasionally dropped before the window has input
focus — the flow tests wait for `activity.hasWindowFocus()` after the first node, never
sleep; and a `MutableStateFlow` counter bumped with `+= 1` from two collectors on the
default dispatcher loses updates — use `update {}`.

## Messaging tests

JVM: `MessagingModelTest` — conversation invariants, the pair key (order-blind, self
refused, malformed stored keys refused), membership intervals (`covers` at both
edges, rejoin as a new interval), message invariants, `MessagePolicy` normalization
(CRLF, controls, bidi overrides and isolates dropped; ZWJ, variation selectors, skin
tones and every script kept; code-point counting; blank/too long), delivery and
retention rules, the record's sequence counter. `MessagingAuthorizationTest` — the
evaluator's conversation rule: direct and circle matrices, terminal memberships, closed
conversations (leave allowed, nothing else), owner/admin without bypass, resource ↔
context mismatches, starting a direct conversation through the ordinary gate, and that
a context without a circle denies every circle-gated action as a mismatch.
`MessagingServiceTest` — one `Phone` per account (own store, own service, the same
circle repository; cross-phone messages only through `ingest`): circle conversation
creation and uniqueness; join-forward on both phones; a circle change reconciling at
once without a read; removal purging the cache and a rejoin as a new interval;
dissolution; direct conversations (shared circle, one per pair in either direction,
candidates, closing when the relationship ends, leaving); sending without a gateway
(AwaitingRemote, draft cleared, nothing to retry) and with the fake gateway (acks,
retries with the same operation id, bounded attempts, reject, unauthorized,
duplicate); storage failure; edit, delete for everyone, delete for me across reload,
reactions; read state, receipts only when opted in, muted total; drafts; pin/archive
ordering; labels; ingestion (dedup, interval, cursor, settling own sends, remote edit/
delete/react/read/delivered); session transitions (expired unbinds, another owner
resets, sign-out and revocation wipe); stale ids; a corrupt store; retention.
`StoredMessagingCodecTest` — exact round trips of both records, the index never
carrying a body, truncation / trailing bytes / version / bad ordinal / flipped bytes /
implausible counts / oversized body / blank id / malformed pair key all `Corrupt`,
model invariants surfacing as `Corrupt`. `NotificationServiceTest` — a message reaching
me once with a conversation target and no body or sender, my own messages silent, a
conversation I cannot open addressing nobody, muted / switch / open-on-screen / quiet
hours, folding into a counting summary, a private conversation started with me as a
quiet line, target re-authorization; an expired session storing and announcing
nothing. `NotificationContractsTest` — target codec `"conversation"`, templates
leak-free for messaging, prefs codec v4 upgrading v1–v3 in place.

Instrumented: `KeystoreMessagingRepositoryTest` — real Keystore: both records survive
a new instance and nothing in `files/messaging` is readable; the empty and unbound
store; conversation-then-index writes; a tampered conversation file dropped and
counted while the index keeps the conversation; a tampered index Corrupt, writes
refused, files kept, reset recovering; a conversation file standing in for the index or
for another conversation refused; orphans removed and missing files empty; a different
owner finding a fresh store; wipe removing files and key; retention per conversation,
across the store, drafts, and the purge of an ended membership. `MessagingFlowTest`
through the real screens with an in-memory store: the empty list and the first circle
conversation created once; a send waiting honestly with the draft cleared and the list
preview; a draft surviving the screen; unread on Circles, in the list and as the "New
messages" line until opened; a private conversation offered only for co-members, one
per pair, named locally, and left; pin/mute/archive shaping the list and a muted
conversation's message suppressed; read receipts off until chosen; edit / react /
delete for everyone / delete for me; removal from the circle closing the open
conversation and purging its cache; a notification target opening the conversation
and sign-out wiping everything; the corrupt store cleared. Messages from other people
arrive only through `ingest`, as the backend would hand them over. Screens are
captured in dark and light runs.

The screen-on cycle in `AndroidDeviceInteractionSourceTest` is **assumption-skipped on a
phone with a secure lock** (`KeyguardManager.isDeviceSecure`): `input keyevent
KEYCODE_SLEEP` locks such a phone and `wm dismiss-keyguard` cannot clear a secure
keyguard, so every later activity test would be refused (`KeyguardLocked`) until a
person unlocked it — earlier green runs had silently depended on the owner's face being
in front of the phone. The registration test still runs everywhere; the cycle runs on a
phone without a lock or an emulator. On the Xiaomi the full suite therefore reports
`OK (N tests)` with N − 1 `STATUS_CODE: 0` and one `STATUS_CODE: -4` (assumption failed).

Two things learned on the Xiaomi: in-app lines stack over the Circles header, so a
flow test that taps the header dismisses them first through the service (as a person
would), never by sleeping; and `uiAutomation.executeShellCommand` returns before the
command runs, so two commands issued back to back (sleep, wake) can land in either
order — read the stream to completion and wait for the state you asked for.

## Navigation, trips and ETA tests

Full reasoning in `docs/adr/0043`. The point of these suites is that a whole journey
runs without a device, a provider or a paid request.

JVM (`shared`): `PolylineTest` — decode/encode round trips and malformed input refused
rather than half-decoded. `RoutePlanTest` — the cache key's 4-dp rounding, so an
identical question is recognised as one. `TripTransitionsTest` — the exhaustive table and
the invariants (`endedAt` exactly with a terminal state). `TripProgressCalculatorTest` —
progress measured *along* the route, not as the crow flies. `EtaTest` — the three sources,
freshness and what may be shown. `ArrivalPolicyTest` — the accuracy-widened radius,
repeated confirmations, the stationary requirement, stickiness once arrived, and driving
*past* the destination not arriving. `ReroutePolicyTest` — hold reasons for a brief
deviation, a live cooldown and a spent budget; a reroute only for a sustained one.
`AuthorizationGoldenTest` — the 12 `ViewTrip` cases inside the 87-case table: a member with
a share allowed on `Basis.TripGrant`; owner and admin denied without one (role is not a
bypass); revoked and expired reasons distinguished; another circle's share not carrying
over; **a grant for one trip not unlocking another**; a location grant not unlocking a trip
and a trip grant not unlocking location; a left member denied; self denied; a trip grant on
a member resource refused as a mismatch. Plus a new pin: every sealed `Resource` kind must
have at least one golden case, read from the interface's own permits list (no
kotlin-reflect), so a new resource kind cannot arrive unchecked.

JVM (`app`): `TripControllerTest` — 12 cases over a replayed journey: 30 fixes buy no
routes, one reroute for a sustained deviation and none for jitter, a failed reroute keeps
the existing route, arrival reported once with collection released, driving past does not
complete. `TripSharePublisherTest` — 11 cases over the sharing promises: a trip with nobody
chosen makes no call at all; starting shares with exactly the chosen circles and a progress
report never opens a second share; choosing before departure discloses nothing; **a refused
share is rolled back rather than reported as sharing**; unchoosing mid-trip revokes at once
and leaves other circles sharing; **a refused revocation keeps the circle chosen and says
so**; choosing mid-trip shares the journey already under way; arriving and cancelling both
end the sharing; a failed progress report is said out loud without ending the sharing; a new
trip is shared with nobody whatever the last one was shared with.

Backend (Testcontainers): `RouteFlowTest` — 8 cases with a recording provider, so no quota
is spent: planned once and the identical question answered from cache, a different question
bought separately, validation before the provider is asked, and every provider failure mapped
to a Cirava reason with no provider text. `TripFlowTest` — 12 cases end to end: a trip visible
to the chosen circle and to no other; a location grant is not a trip share in either
direction; **the response body inspected as text for `polyline`, `latitude`, `longitude`,
`coordinate`, `waypoint` and `encoded`**, so a field carrying geometry cannot be added
unnoticed; revoking one circle stops that circle at once and leaves the trip running for the
others; only the traveller may revoke or report; an arrival ends the sharing rather than
freezing a last ETA; a finished trip takes no further reports; an impossible state change
refused rather than stored; a retried start is the same trip; a trip cannot be shared into a
circle the traveller does not belong to; a member who leaves stops seeing it; an expired share
closes the view by the clock alone, with the upkeep pass recording it afterwards rather than
being what closed it. `CircleAuthorityParityTest` — the `ViewTrip` cases replayed against real
`trips` and `trip_shares` rows through `CircleAuthority`, with the trip grant loaded by trip
id; cases whose context cannot be expressed as rows are skipped **by shape** and the skip
test asserts which, so a case cannot pass by being quietly excluded.

`RoutesLiveTest` (tag `live`, excluded from `test`) is the only suite that calls Google for
real.

## Events and family planner tests (Phase 15)

Full reasoning in `docs/adr/0044`. What these suites check is the product's promises rather
than CRUD: that a circle's plans are the circle's, that attending is not being followed, that
a gap in knowledge never reads as a decision somebody made, and that nothing anywhere produces
the sentence "X is late".

JVM (`shared`): `PlannerDomainTest` — the phase derived from the clock (and a cancelled
gathering never "happening"); `RsvpSummary` counting; `GatheringGrantPolicy` expiry computed
against `now` rather than read off the row; the five arrival states, including **`NotSharing`
distinct from `Unavailable` distinct from `NotStarted`**, a stale ETA reading as a gap, and a
terminal-but-not-completed trip not reading as an arrival; announcement expiry; and no free
text in any `toString`. Plus the checkpoint F additions: a gathering with a venue becoming a
destination the trip flow understands; **the destination named after the venue and never after
the title** (asserted against a gathering called "Surprise party for Dad"); no gathering id
without the sharing choice, with the venue keeping its own provenance; nothing to navigate to
with no venue or once called off; a venue label longer than a destination allows shortened
rather than refused; a blank venue address giving a destination with none.

`RecurrenceTest` — expansion inside a window, weekly-by-weekday, `until`/`count` ends,
exceptions applied per occurrence, and **monthly dates computed from the seed**: the case that
pins Jan 31 → Feb 28 → **Mar 31**, because chaining `plusMonths` clamps to the 28th and then
stays there forever.

`NavigationPolicyTest` — the destination invariants, now including: an event destination names
its gathering, and only an event destination may. Neither half can exist without the other,
because the link is the mechanism by which a gathering's attendees are told anything at all.

`AuthorizationGoldenTest` — the planner cases inside the golden table: a gathering's host,
an invited attendee, circle-wide versus invite-only visibility, and the
`ViewGatheringArrival` cases gated on a `GatheringShareGrant` with revoked and expired
distinguished, a grant for one gathering not opening another, and no other grant type
standing in.

JVM (`app`): `TodayAssemblerTest` — what "today" is allowed to contain and the per-section
cap, so a busy Saturday cannot produce an unbounded screen. `StoredOutboxCodecTest` — 11 cases
on the queue's file format: every kind round-tripping, optional fields absent, an empty queue,
and **rejected whole** on truncation, trailing bytes, an unknown version and an unknown kind,
because half a queue is half of somebody's intent. Plus the key semantics: the same intent
twice collapses, a different gathering does not, and a task's creation and its completion are
not the same intent.

`TripSharePublisherTest` — the four checkpoint F additions on top of the Phase 14 eleven: a
trip to a gathering is reported although no circle was chosen, and its progress follows;
**being seen at a gathering is not being followed by a circle** (no share is opened and the
surface does not claim one); a finished gathering trip stops reporting; and a journey to the
same venue *without* the sharing choice sends nothing at all.

Backend (Testcontainers), `PlannerFlowTest` — the planner end to end, including: a circle's
plans are refused to somebody outside it; an invite-only gathering is genuinely invisible
(absent, not forbidden); only the host may edit or call one off; a stale edit is refused rather
than overwriting somebody; two people ticking the same item is one completion; a recurring
gathering is one row and many occurrences; a calendar window is required and bounded.
Checkpoint F added seven: somebody on their way is shown as on their way **with** an ETA; a
journey that is not to the gathering says nothing about it; a trip cannot claim to be to a
gathering its traveller is no part of, and one that does not exist is refused the same way so
the call cannot be used to discover one; an ETA nobody has refreshed reads as a gap and is not
shown as a prediction; arriving is arriving and giving up is not; **your own line tells you the
truth about your own journey**; and the sharing switch is told what the person actually chose,
his answer and not everybody's.

`CircleAuthorityParityTest` — all thirteen planner actions replayed against real `gatherings`,
`gathering_attendees` and `gathering_shares` rows through `CircleAuthority`, with the arrival
grant loaded by gathering id. The action-coverage assertion has already earned its place: it
failed the build when the harness did not know `GatheringAttendeeResource` names a target,
which had silently excluded every `ViewGatheringArrival` case.

`MigrationsTest` pins the migration list, so adding V009 or V010 is a deliberate edit to the
pin rather than something that slides in.

Device (`PlannerSurfacesTest`, 17 cases): a change still in flight says so; "not invited" never
reads as "hasn't answered"; a completed item is struck through rather than only dimmed;
answering and sharing are two controls and answering "going" does not turn sharing on. Plus
checkpoint F: the venue is handed to the trip flow and **nothing is started by the screen**;
there is no Navigate button when there is no way to get there; the sharing switch opens where
the person left it; and somebody on their way is shown when they expect to arrive — asserted on
the wording ("On the way · about …") rather than the formatted time, which is the device's
locale to decide.

## Messaging sync and safety gateway tests (Phase 16)

Full reasoning in `docs/adr/0045`. What these suites check is that the product's promises survive a
second device: that a retry is not a second message, that two phones agree on an order neither of them
chose, that nothing claims a recipient received anything they did not say they received, and that a
frame or a push payload cannot disclose what a permission would have refused.

JVM (`shared`): the golden table's messaging cases, rewritten onto `Resource.MessageResource` — the
sender edits and deletes their own message, a participant cannot edit or delete somebody else's
(`NotTheSender`, a reason the rule declared for four phases and never returned), reacting to somebody
else's message *is* allowed because that is what a reaction is for, a message action on a conversation
resource is a mismatch and vice versa, and a non-member cannot edit even their own. `MessagingModelTest`
adds `DeliveryTransitions`: nothing reaches `Sent` except from an unsent state, `Delivered` only from
`Sent` — nobody receives what the server never accepted — neither settled state goes backwards, and
re-applying the same kind is a no-op because a retried acknowledgement is ordinary. Plus the pair key:
the separator is a space and **visibly** so, and a key written with the old NUL still opens.

JVM (`app`): `MessagingServiceTest`'s seven drain cases. A message typed with no network leaves by
itself when the network returns — which before Phase 16 it never did, because `retry` was foreground
and somebody had to notice. Two queued messages arrive in the order they were typed and stay two
messages (the reason messaging keeps its own queue rather than the planner's, which collapses by key).
Draining twice cannot produce a second message. A dead network ends the drain rather than being
hammered message by message, while a refusal about one message is stepped over and the queue behind it
still goes. Follow-ups queued offline replay too. And with no gateway there is nothing to drain and
nothing is claimed.

Backend (Testcontainers), `MessagingFlowTest` — 42 cases end to end. Identity and order: a retried send
is the same message answered 200 rather than a creation; a device that believes it is last week cannot
place its message first; the sender's own clock is kept beside the server's and never sorted by.
Authorization: a circle conversation is the circle's and a stranger gets **404 rather than 403**, because
a 403 on a direct conversation's id is a disclosure about two people; editing and deleting belong to the
sender and the rule says so; a stale edit is refused with `StaleEdit` and never merged; a
delete-for-everyone leaves a tombstone holding its place in the order; one reaction per person, replaced
rather than added to, withdrawn deterministically, and anything outside the fixed vocabulary refused.
History and sync: a bounded window with a cursor that is **not offered when it would return nothing**; an
empty conversation is empty rather than an error; one cursor carries every kind of change; a limit past
the maximum is clamped rather than refused. Delivery: nothing is `Delivered` until a device says so, and
acknowledging one's own message is meaningless rather than an error. Read positions: private unless
shared, and a replayed position is accepted and ignored rather than refused, because a phone draining a
queue after a tunnel is not making a mistake. Direct conversations: one conversation whichever end asks,
a stranger with no shared circle refused, and no circle of its own so a dissolved circle does not close
it. Membership: somebody who joins later gets the conversation and not its history; leaving stops the
future without rewriting the past; losing the circle loses the circle conversation; **rejoining gets the
conversation again and not the gap**.

Realtime and wake-ups: a message reaches the other phone without it asking, and the frame's own text is
asserted to contain no body; a phone is not woken about what it just sent; a **direct** conversation
reaches the other person although there is no circle to subscribe to — the case the existing realtime
path could not express; a message owes a durable wake-up that names the conversation without quoting it;
and **only** a new message wakes a phone, not a reaction and not a read.

Reconnect and retention: a phone that missed everything catches up by the cursor with nothing lost and
nothing twice; paging reaches the end without repeating; a device that was never connected starts from
its own joining rather than the beginning, because the *server* applies join-forward. Messages are not
dropped for age; the change log is pruned and the message is not, so a device behind the window is
slower rather than stranded; a conversation nobody is in is closed and then dropped once it has been
dead long enough; a live conversation is never closed by the sweep.

Deletion: **deleting the person who opened a conversation does not empty it for everybody else** — the
first draft of V011 cascaded `created_by` and would have; and deleting an account takes what that person
said on the server, and their reactions with it.

Privacy, five cases rather than a paragraph: a body appears in the authorized read and is absent from
the outbox, the change log, a printed row, a realtime frame and a push payload; an unshared read
position is invisible in both places it could be asked for; a stranger with a guessed id gets 404 on
every route; and a send loop is eventually told no.

`ConversationAuthorityParityTest` replays every conversation and message golden case against real rows
through `CircleAuthority.conversationContext`. Before this phase **all of them were skipped** — honestly,
since there was no server-side conversation, and the skip test named them — which meant no messaging
rule had ever been proven anywhere but the app. It is a separate class from the circle parity test for a
structural reason rather than tidiness: a direct conversation has no circle, so that harness begins by
loading one and would skip every direct case by shape, and those are the majority. Its own skip test
asserts that the only cases it does not replay are the ones no row can express.

`CircleAuthorityParityTest` now also covers the six safety actions. That skip turned out never to have
been needed: a safety decision is made from the resource's subject and the reader's circle standing,
both of which have always been rows, so for four phases nobody had checked that the server agrees with
the app about who may see or acknowledge an alert — for want of a table nothing was reading.

`SafetyFlowTest` — 14 cases. A check-in is the subject's to start and the audience's to see; a retried
start is the same check-in; only the subject ends it and **a person cannot declare themselves missed**,
because a miss is observed rather than asked for; a check-in nobody could keep is refused. An alert says
`Sent` because the server holds it and nothing more; the audience acknowledges and the subject resolves
and neither does the other's job; the subject cannot acknowledge their own alarm; acknowledging twice
changes nothing; an alert belongs to its circle and losing the circle loses it. The **server notices a
deadline the subject's phone could not**, recording when it was observed rather than when the deadline
passed; a completed check-in is never noticed as missed; a finished record is dropped once it is old
enough. And **no coordinate is anywhere on the safety wire**, read as text so a field carrying geometry
could not be added without the test failing.

Device (`SafetyScreenStateTest`): the caveat "Cirava can't deliver them to anyone else's phone" appears while that is true and
is gone once a gateway exists, with the emergency line — the one sentence true either way — still
shown. Both directions, because a screen that understates what happened is as dishonest as one that
overstates it. It is a device test rather than a JVM one because the claim being checked is what is
actually on the screen, and the banner is a composable that a state read cannot stand in for.

Two accounts, by hand (`infra/local/two-account-validation.mjs`): the seven flows a single client
cannot prove — A sends and B receives, B replies and A receives, B goes offline and catches up by its
cursor, an edit, a delete-for-everyone, a reaction, and a read position — driven against a running
backend over HTTP and the realtime socket, with a stranger and the safety endpoints alongside. It
exists because there is no device test that talks to the messaging backend, so without it the
cross-device promises are argued from `MessagingFlowTest` rather than watched. It is two accounts and
not two phones, and the gate that records it says so. `infra/local/privacy-audit-messaging.sh` then
reads the logs, the outbox, the change log, Redis and the conversation and safety tables for the
sentinel those bodies carry — and asserts the sentinel reached the database, because a privacy scan
over nothing passes for the wrong reason.

## Automatic activity tests (Phase 17 Checkpoint C)

Full reasoning in `docs/adr/0046`. `ActivityPolicyTest` — 23 cases in `shared`, no clock and no device:
the whole rule is a value, so it is exercised by a list of speeds.

The bands, at their exact boundaries, and a policy that claims an impossible order cannot be
constructed — nor can one whose dwell is longer than its gap, since such a candidate could never be
promoted at all.

Degraded evidence is `Unknown` **and says which**: mocked, approximate, speedless and stale each report
their own reason rather than collapsing into one shrug. The distinctions are real — an approximate fix
says roughly where somebody is and nothing reliable about how fast, a mocked location is not evidence
of anything, and a sample with no speed is a position rather than a movement. And one degraded sample
does not erase a good run; it fails to extend it, which costs confidence over time without inventing a
change.

Hysteresis, which is the point of the checkpoint. The failure mode the brief names — "Driving, Walking,
Driving, Cycling, Driving" — is tested twice, because it has two forms. From a **cold** start, noise
produces no claim at all and no transitions: the honest outcome, since nothing ever held long enough to
be adopted. Against an **established** reading, the same noise leaves it untouched and tells nobody
anything, which is the case a circle member actually sees. Then: a change is adopted only once it has
held for the dwell, measured from when the candidate **first appeared** rather than from the previous
sample; an adopted reading is dated from that first appearance, so its run length and therefore its
certainty are honest rather than reset; and a candidacy interrupted by one disagreeing sample has to
start over, so a change must be sustained rather than merely frequent.

Gaps. A gap drops the claim instead of carrying it forward, because a tunnel, a flat battery and a
closed app look identical from here. Becoming `Unknown` publishes **no transition** — a rule firing on
"we stopped knowing" would fire on a tunnel and be read by its owner as something having happened. And
the sample that ends a gap starts a fresh candidacy, so recovery is not instant either.

Certainty grows with the run and `Unknown` never has any. **Cycling is never `High`**, however long it
holds, and the model refuses to construct a reading that claims otherwise — the recorded cost of not
taking `ACTIVITY_RECOGNITION`, since a fast walk is about 2 m/s, a slow bicycle about 3, and congested
traffic sits in the same band from above.

Facts. Each adopted activity becomes the fact a person would recognise; stopping driving is its own
fact so "tell me when Dad stops driving" need not enumerate what came next; a fact that names something
must carry its reference, so a place fact without a place cannot be built; a chain deepens with each
action, keeps one chain id throughout, and says so when it reaches the depth limit; and **no fact
carries a coordinate** — a place travels as its id, asserted with the same coordinate-pair pattern the
Phase 16 privacy audit uses.

### Activity on the wire, and driving summaries (Checkpoint D)

`LocationFlowTest` gains five cases, and the first is the one that matters: **activity rides the
location grant and nothing else.** Ana shares with Ben and not with Cy; Ben sees `Driving / High`, and
Cy — in the same circle, with no grant — sees Ana in the *unavailable* list with no activity anywhere
in the response, asserted over the whole serialised snapshot rather than one field. "Not shared" is a
fact about consent and is not an activity.

Then: an upload that could not classify **keeps** the last activity rather than erasing it, dated from
the sample it came from so a reader can tell a kept reading from a current one — the same way position
freshness is already re-derived from `capturedAt`. An unrecognised kind, half a pair, and
high-certainty cycling are each dropped while the **position is still accepted**, because an
unrecognised activity is exactly as informative as none and a point is worth keeping either way; the
cycling case is refused on the server as well as in the domain, so a client bypassing the domain cannot
smuggle past V014's CHECK. An older client sending no activity fields is unaffected. And stopping
publishing takes the activity with the position, because a withdrawn position that left an activity
behind would be the leak the design exists to avoid.

`DrivingFlowTest` — 18 cases. Identity: a drive is stored once and a retry is answered 200 rather than
201, so a phone draining a queue after a tunnel cannot double-count a journey; the drive is filed
against the **token's** account and not the one the body claims. Isolation: one person's drives are
invisible to another, which is a consequence rather than a policy — `DrivingShareGrant` has no server
table, so there is no route taking an account id and nothing that could authorize one.

Validation refuses rather than repairs: a drive ending before it starts, observed for longer than it
lasted, ending in the future, carrying a certainty outside the vocabulary or a negative distance. One
bad drive rejects the whole batch, so a client is never left guessing what landed. A drive with **no**
measured distance is kept, because null is not zero — "could not measure" and "went nowhere" are
different claims.

History is newest-first and bounded, and an oversized limit is clamped rather than refused. Insights
are counts and sums of things that happened: the test asserts the totals and then asserts the response
contains no word that reads as a judgement — no score, rating, risk or verdict — because a driving
score is a judgement this product has no business making from a speed trace it deliberately does not
keep. An empty window is zero drives with a **null** distance, not zero metres.

Privacy: no coordinate-shaped pair anywhere on the driving wire, no field named latitude, longitude,
polyline, coordinate or point, and no column on `driving_summaries` that could hold geometry — read
from `information_schema`, so adding one fails this test. A printed row says how long and how sure and
**not how far**, because a sequence of distances is a routine and a log line is where nobody is
watching what accumulates. Retention drops an aged-out summary and keeps a recent one; deleting the
account takes its drives.

`ActivityCopyTest` — nine cases in `app`. Every activity has a short label and `Unknown` has none at
all, so a caller omits the line rather than printing a hedge; **no activity is ever rendered as
stationary**, which is the distinction the whole model protects. A fresh reading is stated plainly and
an old one says *when* instead of *what*, because "driving" four minutes ago reads as current and is
nearly worthless. A confident reading carries no hedge; cycling explains *why* it can never be certain
rather than looking merely vague, which is the difference between a stated limit and sloppiness. And a
reading timestamped slightly in the future — two clocks disagreeing by seconds, which is routine — does
not become "Driving -3s ago".

## Automation domain tests (Phase 17 Checkpoint E)

Full reasoning in `docs/adr/0046`. The rule, the sentence it reads as, and the pipeline — all in
`shared`, all pure, so the whole subsystem's logic is exercised without a device, a server or a clock.

`AutomationEngineTest` — 24 cases.

**The rule shape refuses what it cannot do.** A personal rule has no circle, so an action needing one
is a rule its author wrote by accident: all four such actions are refused at construction, because
being told months later that a rule never fired is worse than being told immediately. There is no
trigger for becoming `Unknown`. At most five conditions, and not the same one twice. An edit makes a
new version; enabling does not, because disabling must not invalidate executions already recorded.

**The order of the pipeline is asserted, not assumed.** Disabled first. Then **depth** — a runaway
chain stops even when everything else about the fact is valid, and it stops *before* the action.
Then kind, subject and circle. Then the trigger's own detail: `PlaceEntered` for the office arrives as
the right *kind* for a rule about home, so kind alone is not a match. Stopping driving is **one**
trigger, not three, which is why `DrivingEnded` exists at all.

**A condition that cannot be observed fails closed.** Battery, charging and gathering-invitation each
deny when unknown rather than defaulting to true, because a rule that fires when its own test could
not be evaluated does something its author did not ask for. Every condition must hold, not merely one.
A time window is read in the zone the rule was **written** in — 19:30 UTC is 00:30 in Karachi, so
"after 18:00" written in Lahore must not fire an hour early because the server runs in UTC, the
mistake ADR 0044 avoided for gatherings. A window spanning midnight is two ranges with inclusive start
and exclusive end, so two adjoining windows cannot both match one instant. An unparseable zone fails
closed rather than falling back to the server's.

**Authorization is the action's, never automation's.** `permissionFor` returns `SendMessage` for a
message, `CreateAnnouncement` for an announcement, `ManageTask` for a task, `ViewCircle` for a
notification — and **null** for a reminder to oneself, which is "nobody else is involved" rather than
"allowed". One assertion states the whole of decision 10: `Action.entries` contains no
`ExecuteAutomation`, because that would make a rule a standing grant. And a `Run` decision cannot be
constructed without carrying the permission, so there is no path from a fact to an action that skips
the question.

**Idempotency, cooldown and loops.** The execution key is rule, version and fact — so an edit does not
let a fact already acted on be acted on again, and the same version with the same fact is the same key
however many times it arrives. Idempotency is checked **before** the cooldown, because both suppress
the action but they mean different things to whoever reads the history: "we already did this" and "we
are deliberately not doing it again". A cooldown suppresses and then expires; never having run is not
cooling down; and the default is not zero, because the common mistake is a rule firing on something
that recurs faster than its author imagined and the cost of that mistake lands on somebody else. A
chain of actions terminates at depth 3 and keeps one identity throughout, so it can be followed
afterwards.

**Privacy.** A printed rule is identifiers, a version and shapes — never the place, the time, the zone
or the author's own words. Asserted on both the rule and its action, because a rule is a sentence about
a family's habits and a log line is where nobody is watching what accumulates.

`AutomationSummaryTest` — 14 cases, including the brief's own examples verbatim: *"When Mum arrives at
Home after 18:00, notify Arham."*, *"When I start driving, notify Family."*, *"When a plan starts in 30
minutes, remind me."* The verb agrees with whoever the rule is about and the possessive reads naturally
for both ("my trip" / "Mum's trip"); "I" rather than "Me", because a rule about yourself read by
yourself should not be oddly distant. Named day sets are named rather than listed, since "Monday,
Tuesday, Wednesday, Thursday and Friday" is a sentence nobody reads. A duration reads as a duration and
is never hedged — a threshold the author typed is exact, so "about 10 minutes" would be Cirava hedging
their words.

What it must never show is swept across **every** trigger: no identifier, no JSON, no SQL, no internal
fact name, no `null`, and the result is always a whole sentence. A missing name becomes "someone" or "a
place" rather than `acct_7f3a…`, because a gap in the caller's data is better admitted than dressed up.
The author's own words are quoted, so it is clear which part is theirs. And the sentence and the
builder's rows come from one generator, asserted by containment, so a preview and the notification it
promises cannot disagree. Every condition and every action is checked to produce a phrase, so none can
be silently dropped from a rule somebody is reading.

Two of those cases failed first and both were real. The summary **ignored the locale it was handed** —
`ofLocalizedTime` falls back to the JVM default, so a sentence rendered on a server and previewed on a
phone would have disagreed about the one thing one generator exists to keep identical. And the ETA cap
was an arbitrary hour; "tell them when I am ninety minutes away" is an ordinary thing to want on a long
drive, so it is four hours now, still bounded because past that an ETA is a guess.

`AuthorizationGoldenTest` gains thirteen automation cases, and the coverage assertions earned their
keep immediately: both failed the moment the actions existed without them. Creating and viewing belong
to the circle, like a gathering. Editing and deleting belong to the rule's **owner** — with a case each
for the circle's owner and an admin being refused, precisely because "an owner can do anything" is the
assumption this design rejects: a rule is a sentence somebody wrote about their own life.

Two findings came out of writing those cases. A **personal** rule has no circle, so ownership must be
decided before the circle gate — the same pre-gate pattern safety and conversations already use, and
without it a rule about somebody's own phone was unanswerable. And the consequence is pinned rather
than left to be discovered: somebody removed from a circle **can** still delete the rule they wrote in
it. That is good hygiene rather than a hole, because whether it *runs* is settled at execution by the
action's own permission. The three gate sweeps route through one `expectedGateDenial` helper that
spells this out, so "denied for a different reason" stays a decision somebody made.

`CircleAuthorityParityTest` gains a test whose only job is to **date a gap**: the automation actions
are not yet replayed against rows, because at Checkpoint E there is no `automations` table and a replay
would rebuild the context the golden case already carries and pass without testing anything — which is
exactly how messaging and safety went unverified for four phases. It fails the moment somebody adds
them to `circleActions` without doing the work, and has to be deleted when they do.

## Automation on Android (Phase 17 Checkpoint G)

`AutomationCopyTest` — 14 cases in `app`. The hard copy here is the execution history, because the
rows worth reading are the ones where **nothing happened**, and a person reading "nothing happened"
needs to know which nothing it was without a vocabulary lesson.

So: every engine skip reason has a sentence and **none of them is the enum name** — showing
`TriggerMismatch` raw would be the equivalent of "Passkey failed", technically accurate and useless.
A denial says *Cirava isn't allowed to do that any more* and deliberately contains neither "error" nor
"failed", because the rule was fine and the permission had gone; somebody told "something went wrong"
goes looking for a bug instead of a consent. Only a denial is drawn attention to — highlighting every
row highlights none. An outcome a newer server names that this build has never heard of still says
"Didn't run", which is true and less wrong than an empty row. And the screen admits it keeps 30 days,
because somebody looking for last month would otherwise conclude it never happened.

The builder's blocker names **one** thing to fix, in the order a person builds: the action is not
mentioned until the trigger exists, since a list of everything missing is a worse prompt than the next
step. The device-only constraint — battery, charging and saved places cannot be part of a circle rule —
explains itself and offers the way out rather than quoting a rule, because it is the constraint that
most surprises people. And the builder states that **a rule is not a grant**, above the choices rather
than in a help screen, because people assume the opposite.

Every server refusal has a sentence that is not its reason code. A stale edit says somebody else
changed it and to open it again, not that the save failed. An unreadable rule blames the app's version,
because that is whose fault it is. A pending write is never worded as "Saved". The no-backend state
says *why* automation needs a server rather than showing an empty list that looks like "you have none".
And one sweep asserts that no automation sentence anywhere leaks an identifier, a brace, a `null`, a
fact-kind name or SQL.

Not tested on a device yet: the three screens compile and `compileDebugAndroidTestKotlin` is green, but
no instrumented case drives them. That is Checkpoint I's work, and a screen nobody has opened on a
phone is not evidence of anything.


## Gathering creation, the venue picker and the fact sources (Phase 17 Checkpoint H)

`PlannerVenueCopyTest` — 10 cases in `app`, on a JVM. The two sentences worth testing are the ones a
person acts on: that a gathering with **no venue** is described as valid rather than as an error ("A
gathering works without one — it just can't offer directions"), and that a build with no place
provider says so and names the two ways that still work. No search error names the provider, its
quota or a key — the person did nothing, can do nothing about it, and none of that is theirs to be
shown. A sweep asserts no copy carries an identifier or anything that looks like a coordinate.

`GatheringCreationTest` — 19 device cases. The ones that matter are about the window, because it is
the part that passes locally and is wrong for the person who planned it: the screen is driven with
`Asia/Karachi` and a fixed date, and 19:00 on 3 October must come back as `14:00Z`. An all-day
gathering has **no end** rather than a pretend one. A map point cannot become a venue until somebody
has named it, because coordinates are not a label anybody recognises. Choosing a saved place copies
its name and address, and the screen says that it stays private. Every stepper carries what it does,
so "−" is not the whole label with TalkBack. And a sweep asserts no coordinate reaches the screen.

`AutomationFactSourcesTest` — 17 backend cases over Testcontainers, on the seam that did not exist
until this checkpoint. These are the tests that would have caught what two checkpoints missed:

- A **refused** cancel emits nothing. A rule acting on an event whose transaction rolled back would
  have told a family dinner was off when it was not.
- An **invite-only** gathering emits no fact to the person it is for. A surprise party must not leak
  through the newest mechanism in the product. This is also the test that rejected the first attempt,
  which reused the planner's notification fan-out: that list excludes the actor, so a one-person
  circle emitted nothing and a cancelled gathering never reached the person who cancelled it.
- A gathering starting soon carries **how long until it starts**, so each rule's own lead decides; a
  gathering beyond the look-ahead is not scanned, and a cancelled one is not reported as upcoming.
- The scan is **read-only**: the reminder query *claims* the gatherings it sends, so a scan that
  reused it would have quietly eaten somebody's reminder. This test fails if somebody optimises the
  two into one query.
- `Arriving` and `Completed` emit **different** facts, because arrival being confirmed is not arrival;
  `Abandoned` emits none at all, because losing location is not arriving and must never fire a rule
  that says it was.
- A progress report with no remaining time emits no approach, since the threshold could not be
  measured.
- An **unconnected** bus drops the fact and the gathering still cancels — the window between
  construction and wiring, and any deployment with no automation.
- And one end-to-end case creates a rule over HTTP, cancels the gathering, and asserts the rule
  **actually ran**. Before this checkpoint that assertion would have failed with everything else
  green.


Two more cases cover the condition that reads the server's own activity row: a "while driving" rule
does **not** run when nothing has been observed (failing closed, which was the only outcome available
before this checkpoint because nothing filled the observation), runs when a recent reading exists, and
does not run again once that reading has gone stale. The stale case creates its gathering *before*
advancing the clock, because a thirty-minute jump expires the access token and a 401 would look like a
failure of the thing under test.

`AutomationEngineTest` gains 5 cases for the threshold comparison: a reminder fires inside its own
lead and not outside it, the boundary is inclusive, a lead that could not be measured does **not**
fire, a trip threshold behaves the same way, and the triggers that carry no threshold are unaffected
by an absent measurement. The first of those is the regression test for a bug the function's own doc
comment described while the code did the opposite.

## Passkey hardening tests (Phase 17 Checkpoint B)

Full reasoning in `docs/adr/0046`. These are narrow on purpose: `PasskeyFlowTest` already proves the
ceremonies against a real authenticator model, so what is added here is the four things the audit found
and one thing writing a test for the audit's own claim discovered.

JVM (`app`), `PasskeyFailureCopyTest` — fifteen cases. Every `AuthFailure` has its own headline, so no
two causes can read the same; none of them is the message the brief forbids; and none leaks a
challenge, an origin, a signature, a credential id or anything else cryptographic, asserted by
substring over the whole set rather than reviewed by eye. The association failure is checked for the
sentence that matters — *"this isn't your phone's fault"* — because the wording it replaced sent people
to look at their own settings for a fault that was Cirava's. Then the readiness verdict: a correctly
configured relying party with this build's certificate is ready; the configuration this project
**actually ran with** (`rpId=localhost`, no Android origin, no fingerprint) reports all three reasons at
once *and not a fourth* — with nothing published there is nothing for this build to be absent from;
a debug build against a release-only server reports exactly `ThisBuildCertificateNotPublished` and
nothing else, which is the §19 distinction made falsifiable; fingerprint comparison ignores colons and
case, because `keytool` and a config file disagree about both; a package mismatch is its own problem;
and an unreadable signing certificate is reported rather than passing quietly. Plus the two signal
documents, asserted by key name — the platform takes them as JSON strings, so a wrong key would fail
silently at runtime and leave a stale credential on every device — and the relying-party id read from
both shapes the server emits (`rp.id` for registration, `rpId` for authentication) so the app cannot
signal against a host the server is not using.

Backend (Testcontainers), `PasskeyHardeningTest` — eleven cases.

**Discoverable credentials.** The registration document asks for a resident key in both the modern and
the legacy field. This is the assertion that would have caught a credential nobody could find: the
authentication document deliberately sends `allowCredentials: []`, so a non-discoverable credential
enrols cleanly and then fails at every sign-in with every check passing.

**The challenge.** An expired challenge answers `PasskeyChallengeExpired` and one that was never issued
answers `PasskeyInvalid` — a guessed id learns nothing, while a slow ceremony is told the one thing it
can act on. And **a challenge is burned even when the response that follows is rubbish**, which is the
case that failed first: `register` consumes the challenge inside the transaction that verifies the
credential, and posting `{}` threw an exception neither catch clause named, so the transaction rolled
back and the challenge was still live. That is precisely the hole burn-before-validate exists to close,
and it was open until this test was written.

**Revoke all.** Removes every passkey in one transaction and answers with their ids, because after the
call there is nothing left on the server to ask for and the credential provider still holds them until
it is told otherwise. Idempotent — a second call is an empty list, not an error — and scoped: revoking
mine leaves yours alone.

**Configuration.** The endpoint needs no session, which is the point. It reports exactly what was wrong
with this project's own backend, all four problems at once because all four were true at once; a
correctly configured relying party reports none, keeps the Android origin out of the web list a client
renders, and lists fingerprints rather than counting them; and an rp id with a scheme, a port or no
value at all is refused, because nothing can fetch asset links from any of them.

**The maintenance pass runs with the outbox disabled.** The regression for a coupling nobody had
written down: `startMaintenance` used to sit inside `if (config.outbox.enabled)`, and every test in
this repository runs with the outbox **off** by default — which is exactly why nobody noticed that
expired WebAuthn challenges were never purged, planner reminders were never sent, and the pass that
makes the server notice a missed check-in never ran. The test inserts one expired and one live
challenge, forces the lazy test host to start the module with a single request (without which the test
would pass or fail for a reason unrelated to the pass), polls rather than sleeps, and asserts the
expired one goes and the live one stays: a purge, not a truncate.

## Compose rule and the "No compose hierarchies" failure

`CiravaNavHostTest` and `CircleFlowTest` now use `createAndroidComposeRule<ComponentActivity>()`
(explicit `ActivityScenario`, moved to RESUMED before `setContent`, then a `waitUntil`
for the first expected node) like every later class. The remaining occurrences of "No
compose hierarchies found" were traced with logcat to the phone being used during a
run: the browser, Instagram and the MIUI launcher took the foreground at 14:33 on
2026-09-16 while `CircleFlowTest` was running, which sends the test activity to the
background. **Do not use the phone while a suite runs.** Three consecutive fully green
runs were recorded once it was left alone.

## Instrumented identity tests

`KeystoreCredentialStoreTest` runs against the real Android Keystore and only means
something on hardware: round trip, ciphertext-is-not-plaintext, single-bit tamper →
`Corrupt`, truncation → `Corrupt`, clear removes file *and key*, atomic overwrite, and
an old file restored after clear does not decrypt.

`BackendIdentityDeviceTest` (Phase 11c) signs the phone into the developer's backend
over the LAN: a real code read from the local mail sink (`/v1/_local/mail`), the
session stored under the Keystore, `/v1/account` and `/v1/sessions` through the one
refresh path, sign-out (the server then refuses the old token), deletion and revival.
It needs `CIRAVA_BACKEND_BASE_URL=http://<pc-lan-ip>:8080` in `local.properties`, the
compose stack up and the backend running (infra/local/README.md); without the address
it is *skipped and says so* — count it in the run's zeros, never in its -4s. The
passkey ceremony is exercised on the phone only against the hosted HTTPS environment
(ADR 0033 §3, `infra/cloud/README.md`).

`CiravaNavHostTest` covers the sign-in screens without a backend: the email step, the
code step (six digits only, cancel), the locked state, the account screen with devices
and passkeys routing every action, and the offline account area.

MIUI resets the background-activity-start appop on every reinstall: run
`adb shell appops set com.cirava.app 10021 allow` after `installDebug` or the runner's
first activity start is aborted ("Abort background activity starts") and the suite
hangs on its first test.

JUnit 4 rule that bit once: `@Test` methods must return `Unit`. A test written as
`fun x() = runBlocking { … assertThrows(…) }` infers the exception type as its return
type and the whole class fails to initialise. Declare `: Unit`.

## Instrumented tests (device)

On a stock Android device or emulator:

```
./gradlew connectedDebugAndroidTest
```

Requires a connected, **awake and unlocked** device. `connectedDebugAndroidTest`
uninstalls the app when it finishes, so reinstall before any manual check afterwards.

**On the Xiaomi (MIUI/HyperOS), do not use `connectedDebugAndroidTest`** — see the
MIUI section for why. Use the install tasks plus the runner directly:

```
./gradlew installDebug installDebugAndroidTest
adb shell appops set com.cirava.app 10021 allow
adb shell appops set com.cirava.app.test 10021 allow
adb shell am instrument -w -r com.cirava.app.test/androidx.test.runner.AndroidJUnitRunner
```

**Reproducible device prerequisites, every time, in this order** (Phase 9 hardening):
`installDebug` **resets MIUI appop 10021** for `com.cirava.app` — re-run the two `appops set`
lines after *every* install of the main APK, or the test activity is refused
("MIUILOG- Permission Denied Activity") and the first test hangs on its lifecycle sync.
Then `pm grant` the permissions the run needs (`POST_NOTIFICATIONS`, `ACCESS_FINE/COARSE_LOCATION`),
`settings put global stay_on_while_plugged_in 7`, wake and dismiss the keyguard, set
`cmd uimode night yes|no`, and leave the phone untouched: any app taking the foreground
backgrounds the test activity. Verify the installed APK md5 matches the build output before
calling a run "on the exact tree".

The runner's `-r` output is the authoritative result on this path: each test reports
`INSTRUMENTATION_STATUS_CODE: 0` on pass, and the run ends with `OK (N tests)` or
`FAILURES!!!`. There is no Gradle XML on this path; read the runner output.

To run one class and see a real stack trace on any device:

```
adb shell am instrument -w -r -e class 'com.cirava.app.CiravaNavHostTest' \
  com.cirava.app.test/androidx.test.runner.AndroidJUnitRunner
```

### Diagnosing a hang

`InstrumentationSmokeTest` has no rules and no Compose. Run it first.

- **It passes, Compose tests hang** → the host activity is not launching or Compose is
  never idle. On MIUI, see below.
- **It hangs too** → the instrumentation path itself is broken (signing, targeting,
  device restrictions). Nothing above it can be trusted.

## MIUI / HyperOS devices (the Xiaomi test phone)

Phase 12 additions: `POST_NOTIFICATIONS` must be granted for the continuous-sharing
service's notification (`adb shell pm grant … POST_NOTIFICATIONS`); HyperOS's own battery
saver is not `PowerManager.isPowerSaveMode` (`settings put global low_power 1` leaves the
flag false) — a saver in effect shows only as fewer fixes; and the phone's USB link drops
under long runs on this cable — every device command here has a timeout so a drop fails
loudly instead of hanging.

Phase 16 addition, about the wireless transport: **a single `adb connect` timeout is not evidence the
phone is gone.** It returned WSAETIMEDOUT with port 5555 provably open, and the very next attempt
connected. ICMP is blocked on this host, so `ping` saying "Destination host unreachable" is not
evidence either; a TCP probe of 5555 and the ARP table are. The phone does also leave the network on
its own (the transport reads `offline`, then the port stops answering) and comes back a few minutes
later, so a watch loop beats a verdict. Because `svc power stayon true` only holds while charging and
a wireless session is not charging, raise `screen_off_timeout` before a long run — and put it back.

Two device-side conditions must hold or Compose UI tests hang **indefinitely with no
exception and no timeout**, because the test process sleeps waiting for a frame that
never comes.

**1. Background activity start must be allowed.** `am instrument` starts the app process
with no foreground UI, so the Compose rule's activity launch counts as a "background
start", which MIUI silently rejects (visible as `rejectTime` on op 10021). Allow it for
both packages:

```
adb shell appops set com.cirava.app 10021 allow
adb shell appops set com.cirava.app.test 10021 allow
```

Equivalent UI path: App info → Other permissions → *Display pop-up windows while running
in the background*. Verify with `adb shell appops get com.cirava.app 10021` — a
`rejectTime` on it is MIUI telling you exactly when it blocked a launch.

**The grant survives `adb install -r` but not an uninstall.** AGP's
`connectedDebugAndroidTest` runner uninstalls the packages before installing them, which
discards the grant on every run — so that task hangs on this device no matter what. The
`installDebug` / `installDebugAndroidTest` Gradle tasks use `install -r` and keep it.
(`android.injected.androidTest.leaveApksInstalledAfterRun` was tried and does not help:
it only affects cleanup *after* the run, not the uninstall *before* it.)

**Run the suite over Wi-Fi adb, not the cable.** This cable drops under long runs, and a drop
mid-run looks like a pass: `am instrument` prints its first class and exits **0** with nothing
having run (the same false green as AGP's task, below). Pair once per session and target the
network transport, which survives a cable drop and lets the phone be unplugged entirely:

```
adb tcpip 5555 && adb connect 192.168.18.142:5555
adb -s 192.168.18.142:5555 shell am instrument -w com.cirava.app.test/androidx.test.runner.AndroidJUnitRunner
```

The MIUI appops and `POST_NOTIFICATIONS` grants work over this transport too — they need *adb*,
not USB (`infra/local/README.md` has the full topology, and why the app's own LAN traffic never
touched the cable). Always read the printed `OK (n tests)` or the XML; never the exit code.

**2. The phone must be awake and unlocked.** USB installs fail with
`INSTALL_FAILED_USER_RESTRICTED` when the screen is off, and a 60-second screen timeout
will darken the display mid-run. For test sessions, enable Developer options → *Stay
awake* (`adb shell settings put global stay_on_while_plugged_in 7`).

Diagnosed 2026-09-15: with op 10021 at `ignore`, `CiravaNavHostTest` hung for 400s+ and
was killed; with it at `allow`, it passes in ~2s, repeatedly.

**AGP 9.4 false green:** `connectedDebugAndroidTest` returned exit 0 while its runner
logged `AndroidTestRunner failed ... INSTALL_FAILED_USER_RESTRICTED` and no test ran.
Confirmed with the exit code captured directly, not through a pipe. Read the XML.

### Resolved: "Start driving" losing the foreground was stale install state (2026-09-25)

For a stretch, `DrivingFlowTest`'s two tests that actually `performClick()` on "Start driving"
failed with `IllegalStateException: No compose hierarchies found in the app` on the first
`waitForText` after the tap — four times running, including with a single `-e class …#test` run,
so not suite interaction. The activity was seen to launch (`mFocusedApp=com.cirava.app/…`) and
then vanish ~1.5 s later, leaving `com.miui.home/.launcher.Launcher` in front. No `FATAL`, no
crash dialog, op 10021 `allow`, location and `POST_NOTIFICATIONS` both granted.

**It was not the code.** An on-device A/B over four builds settled it, and disproved the obvious
suspicion that the Navigation SDK swap was to blame:

| Build | Result |
|---|---|
| `b9b0cae` (before the Navigation SDK migration) | OK, 6 tests |
| `64ea2c4` (the migration itself) | OK, 6 tests |
| `3b9bc56` (checkpoint C) | OK, 6 tests |
| `3b9bc56` + the then-uncommitted trip-sharing sources | OK, 6 tests |
| the working tree, freshly `installDebug`'d | OK, 6 tests |

What cleared it was a clean `installDebug` / `installDebugAndroidTest` pair. The failing stretch
followed a `connectedDebugAndroidTest` run, which **uninstalls** both packages, plus a
`pm clear`; some MIUI per-app state does not survive that intact, and re-granting op 10021 alone
did not restore it.

**How to apply:** if Compose tests start dying mid-test on this phone after an uninstall or a
`pm clear`, reinstall both APKs with `installDebug` + `installDebugAndroidTest` before believing
the failure. And do not conclude "regression" from a suite that was green on a different install
— bisect on the device; it costs one build per point and it is the only honest answer.

## Test dependency versions and API 37

`espresso-core` 3.5.1 fails on API 37 with
`NoSuchMethodException: android.hardware.input.InputManager.getInstance` — Espresso's
input-injection strategy reflects on a hidden method that no longer exists there. The
catalog pins the current stable `espresso-core` 3.7.0 and `androidx.test.ext:junit`
1.3.0. Both build and pass on Android 15. Whether 3.7.0 fully resolves the API 37
reflection is **not yet verified on an API 37 device**; re-check when one is used.

## Memory

Do not run an emulator and a Gradle build at the same time on this host. Doing so
exhausted native memory and crashed the Gradle daemon (`hs_err_pid*.log`). Prefer the
physical device; if an emulator is unavoidable, stop it before building and stop Gradle
daemons (`./gradlew --stop`) before booting it.

Docker counts as a second machine here, and closing its window does not stop it: `vmmemWSL` held
1.4 GB after Docker Desktop was closed, and both `:app:lintDebug` and `:app:minifyReleaseWithR8`
died with `hs_err_pid*.log` until `wsl --shutdown` had actually run. Raising `-Xmx` makes that
failure *worse*, not better — the allocation that fails is native. Since the backend suite needs
Docker and R8 needs its absence, run the backend suite first, then stop Docker, then build.

### Live integration gate — run 2026-09-24

Both external integrations were exercised against the real providers on the Xiaomi and a
LAN backend. What was observed, and what it proves:

| Leg | Evidence |
|---|---|
| Maps SDK renders with a real key | `MapLiveRenderTest`: `onMapLoaded` reached, `availability=Available`, loading cover cleared, no authorisation failure in logcat |
| Camera obeys the person | Real `swipeUp` on the map surface → `Manual`/`Keep`; arriving data did not take it back; Recenter → `Follow` |
| Places (New) reaches Google | `GooglePlacesLiveTest`: 5 real predictions, then details in the same session |
| App → backend → Brevo → inbox | Phone's sign-in screen → `POST /v1/auth/email/start -> 202`, `email.brevo status=201`, one `email_challenges` row, code read from Gmail by hand and accepted: `POST /v1/auth/email/verify -> 200`, one account + session + device, challenge consumed with only a hash stored |
| Wrong code | Five attempts → `401` each; the **correct** code afterwards → `401` (attempts exhausted) |
| Expired code | 5-second TTL, verified after 8 s with the correct code → `401`, `reason=CodeExpired` |
| Per-address limiter | Four starts for one address → `202, 202, 202, 429` (policy is 3 per 10 min) |
| Revocation on hardware | `aRealFixOnOnePhoneReachesOnlyTheAuthorizedPhoneAndStopsOnRevocation` passes with the backend up |

Suites that day: shared 234, app 298, backend 106, instrumented **118 passed / 2 skipped
(assumption) / 0 failed of 120**, lint clean, release/R8 built. Privacy audit clean:
no coordinate or token in the backend log or logcat, Redis holding only rate-limit keys,
no coordinate in the outbox or any audit table.

**The key used was not restricted.** A plain `places:searchText` curl from a PC returned
results, which an Android-restricted key refuses — see the probe in `infra/local/README.md`.
Restricting it (and rotating both credentials, which had been exposed) is the open item.


### Phase 16 gate — run 2026-09-28

| Suite | Result |
|---|---|
| `shared` | 346 tests, 0 failed |
| `app` unit | 356 tests, 0 failed |
| `backend` (Testcontainers) | **211 tests, 0 failed** — re-run from `cleanTest`, not an up-to-date result |
| `:app:lintDebug` | clean — `lint-results-debug.txt` says "No issues found." |
| `:app:minifyReleaseWithR8`, `:app:assembleRelease` | OK — 58 MB unsigned release APK, keep rules intact |
| Instrumented on the Xiaomi (`am instrument`, **wireless** adb) | **OK — 144 tests, 0 failed** (second run; the first found 8) |
| `SafetyFlowTest` alone, after the fix | OK — 9 tests, 0 failed |
| Two-account messaging and safety (`infra/local/two-account-validation.mjs`) | **OK — 50 checks, 0 failed** |
| `infra/local/privacy-audit.sh` | clean |
| `infra/local/privacy-audit-messaging.sh` | **all checks passed**, and not vacuously |

Backend went 153 → 211 and `shared` 339 → 346 across this phase; 42 + 14 + 2 of those 211 are
`MessagingFlowTest`, `SafetyFlowTest` and `ConversationAuthorityParityTest`, which is exactly the 58.
The device suite went 143 → 144: the one new case is the banner truthfulness test below.

**The hardware run earned its place: it failed, and no JVM suite could have caught why.** The first
full run was 144 tests, **8 failed**, all of them in the device `SafetyFlowTest`. The cause was
mine and it was gratuitous. Fixing the unconditional caveat (ADR 0045 decision 21) I also renamed
the two `DegradedBanner` titles that carry it — `"Alerts stay on this phone for now"` →
`"…on this build"`, and `"No remote delivery yet"` → `"No remote delivery on this build"`. Six tests
wait on the first string in their `openSafety()` helper and one asserts the second, so they timed
out or failed `assertExists`. Nothing about the *behaviour* was wrong; the wording had moved out
from under the assertions.

The repair was to put both titles back, not to update the tests. The defect being fixed was that the
caveat showed unconditionally, never its wording, and those titles are only ever rendered when
delivery genuinely is unavailable — so "for now" and "yet" were true where they appear. **Renaming
copy is a behaviour change when a test pins that copy**, and the smaller change is the one that
leaves seven assertions untouched. Second run: 144 tests, 0 failed. Read from logcat:

```bash
adb -s 192.168.18.142:5555 logcat -d | grep -E "TestRunner: (run finished|failed:)"
```

Two `assumption failed` lines are expected and are not failures — `screenTurningOn_isOneInteraction`
and `LocationProviderBenchmark.bothProviders`, the same two as the Phase 14 gate. `am instrument`
printed `INSTRUMENTATION_CODE: -1` on the green run as well as the red one, which is the rule this
file already states from a different cause: **the exit code and the trailing code mean nothing; read
`run finished: n tests, m failed`.**

**`adb connect` timing out once is not evidence the phone is absent.** The first attempt of this gate
returned WSAETIMEDOUT and `adb devices` was empty, which looked exactly like a phone that had left
the network. A TCP probe said otherwise:

```bash
for i in $(seq 2 254); do (timeout 1 bash -c "echo > /dev/tcp/192.168.18.$i/5555" 2>/dev/null && echo "192.168.18.$i:5555 OPEN") & done; wait
```

Port 5555 was open at .142, and the very next `adb connect` succeeded. ICMP is blocked on this host,
so `ping` reporting "Destination host unreachable" is not evidence either — the ARP table and a TCP
probe are. Later in the gate the phone *did* leave: the transport went to `offline`, then the port
stopped answering entirely, and it returned on its own about four minutes later. Before the second
run the screen timeout was raised (`settings put system screen_off_timeout 1800000`) because
`svc power stayon true` only holds while charging, and a wireless session is not charging. **That
setting was left at 30 minutes and the original value was not recorded** — worth putting back.

**The two-account leg is two accounts, not two devices, and the distinction matters.**
`two-account-validation.mjs` drives three real accounts — a sender, a recipient and a stranger —
through the real server, real Postgres, real Redis, over HTTP and the realtime socket. There is no
device test that talks to the messaging backend, and writing one is a checkpoint's work rather than a
gate's, so what is proven here is the server and the wire, not two phones agreeing. Fifty checks, in
the order the phase brief asked for them: A sends and B is nudged over realtime without asking and
reads the body through the authorized endpoint, while A is *not* nudged about its own send and the
frame's own text contains no body; B replies and A receives it, with both messages in one order
neither client chose; B goes offline, A sends twice, B reconnects and its cursor returns exactly
those two — nothing lost, nothing twice; the sender edits and a stale edit is `409` and B's edit of
A's message is `403`; B reacts and A sees it and a reaction outside the vocabulary is `400`; a read
position is invisible until B opts in, then travels as a client message id, and a replayed older
position is accepted and ignored rather than moving backwards; nothing is `Delivered` until B
acknowledges and then it is; a delete-for-everyone leaves a tombstone holding sequence 3 and the body
is gone from the read; a stranger gets **404 rather than 403** on both the conversation and a send
into it. Then safety across the same two accounts: a retried start is the same check-in, the audience
sees it and a stranger is refused rather than handed an empty state, an alert says `Sent` and nothing
more, the subject cannot acknowledge their own alarm, the audience acknowledges (twice, changing
nothing) and cannot resolve, the subject resolves and cannot declare themselves missed, and no
coordinate is on any of it.

**Privacy, with the databases and the logs actually populated.** `privacy-audit.sh` is clean: no
coordinate-shaped pair and no token-shaped value in the backend log or in the Cirava lines of a
38,000-line device logcat, Redis holding only rate-limit keys — and the run before this one caught
`rl:messaging-send`, `rl:messaging-read`, `rl:messaging-write`, `rl:safety-urgent`, `rl:safety-read`
and `rl:safety-write` among them, which is the new policies being enforced rather than declared.
`privacy-audit-messaging.sh` covers what that script predates. Every body and note the two-account
run writes carries the sentinel `ZZSENTINEL`, and it appears in **none** of: the backend log, its
stderr, the device logcat, `outbox_events.payload`, `conversation_changes`, any Redis value, or an
audit table. The same scan asserts the sentinel **did** reach `messages.body` (9 rows) and
`safety_sessions.note` (3 rows), because a privacy scan over an empty database passes for the wrong
reason. No token, no labelled six-digit code, no `xkeysib-`, no plaintext-code column on
`email_challenges`, no coordinate column on any of the ten messaging and safety tables, and zero
`email.brevo` lines. What the log does hold is the audit trail without the content:
`http POST /v1/conversations/<id>/messages -> 201`, and the id of the message, and nothing it said.

**Both of my own privacy checks produced a false positive first, and the shapes are worth knowing.**
A coordinate regex of a single decimal matches an ISO timestamp's fractional seconds
(`…T03:52:36.610334Z` → `36.610334`) — which is why `privacy-audit.sh` looks for a *pair* and prints
every hit for a person to judge. The messaging scan now reports all three numbers: decimals found,
coordinate-shaped pairs, and what is left once timestamps are removed (10 / 0 / 0). And a check for a
labelled sign-in code, `code[=: ]+[0-9]{6}`, matched MIUI's own `mHashCode=155062186` on launcher
lines that name Cirava by intent component; it now requires that "code" not be preceded by a letter.
Neither was a product defect, and neither would have been visible without reading the hits.

**No real email was sent, and four independent things say so**: the launcher printed
`provider=local`, the backend's own start line says `email=local`, `/v1/_local/mail` answers 200
(that route is registered *only* when the profile is Local and the provider is the in-memory sink, so
its presence is an exact answer and not a heuristic), and `email.brevo` appears zero times in the
log. `RequireMailSink.orFail` then guards the four sign-in device tests, and all four passed — which
is the first time this gate has exercised the guard's pass-through on a full hardware run.

Defects this gate caught, all fixed before it passed:

- **Eight device tests, from renaming copy that seven of them pin** — above. The interesting part is
  that the rename was a side effect of a correct fix, and the wording it replaced was not wrong.
- **The safety screens told the person a lie, and Checkpoint E is what made it one.**
  `SafetyCopy.REMOTE_LIMITATION` said "Alerts are recorded on this phone. Cirava can't *yet* deliver
  them to anyone else's phone" as a compile-time `const`. That was exactly true while
  `SafetySyncGateway` had no implementation and false from the moment E bound one — a sentence that
  ages into a falsehood because it was written as a fact about the code rather than a reading of it.
  It matters in the one direction people assume is safe: somebody told nobody had been reached might
  not call the person they should have. `remoteLimitation(remoteDeliveryAvailable)` now returns null
  when delivery works, so the banner disappears rather than finding a different caveat, and
  `helpRecorded(alert)` reads the alert's own per-person delivery rows instead of guessing.
  `home_saysCiravaCannotReachAnyone_onlyWhileThatIsTrue` pins both directions on the device and
  passed on hardware.
- **`NonObservableLocale` at `CalendarScreen.kt:101`** — `Locale.getDefault()` in a composable does
  not recompose when the person changes their locale. Lint's suggested `LocalLocale` does not exist
  in this Compose version; `LocalConfiguration.current.locales[0]` is the one that does.

Carried forward, stated rather than implied: reminders for recurring gatherings are still not sent;
there is still **no device test that talks to the messaging backend**, so two phones agreeing is
argued from the server side rather than observed; the phone's screen timeout was left at 30 minutes;
and the owner-only items from the Phase 14 gate below — rotating the three exposed credentials,
restricting the Android Maps key, and verifying a real Brevo sending domain — remain open and are not
things this gate could close.

### Phase 15 gate — run 2026-09-26

| Suite | Result |
|---|---|
| `shared` | 339 tests, 0 failed |
| `app` unit | 349 tests, 0 failed |
| `backend` (Testcontainers) | 153 tests, 0 failed |
| Instrumented on the Xiaomi (`am instrument`, **wireless** adb) | **OK — 143 tests, 0 failed** |
| `PlannerSurfacesTest` alone | OK — 17 tests, 0 failed |

126 at the Phase 14 gate plus the 17 planner cases is 143, which is the whole suite and not a
subset of it.

**The cable was not needed.** The phone had already been put into `adb tcpip 5555` mode in an
earlier session, so `adb connect 192.168.18.142:5555` reached it with USB unplugged — `adb devices`
being empty means *no transport is connected*, not that none is possible. Try `adb connect` before
concluding a device gate cannot run.

```bash
adb connect 192.168.18.142:5555
GRADLE_USER_HOME=E:/GradleHome ./gradlew :app:installDebug :app:installDebugAndroidTest
adb -s 192.168.18.142:5555 shell appops set com.cirava.app 10021 allow
adb -s 192.168.18.142:5555 shell appops set com.cirava.app.test 10021 allow
adb -s 192.168.18.142:5555 shell am instrument -w com.cirava.app.test/androidx.test.runner.AndroidJUnitRunner
```

Use `am instrument`, not `connectedDebugAndroidTest` — see "MIUI / HyperOS devices" above for why
that task hangs on this phone.

**Two things about reading the result, both seen in this gate.**

The first whole-class run after installing printed the class header and then produced nothing for
ten minutes, with the launcher in front and the app process alive — the hang described above. A
single-test run immediately afterwards passed in 2.4 s, and the same whole class then passed 17/17.
One warm-up run is not a diagnosis, so no mechanism is claimed here; what is worth knowing is that
**a first run producing no result is not evidence of a broken test.** Re-run before believing it.

`am instrument`'s own stdout was **truncated** in the full-suite run: it printed dots as far as
`TripSharingSurfaceTest`, stopped, and exited 0 with no `Time:` and no `OK (n tests)` line — while
the run itself continued to completion. The USB cable was reconnected mid-run, adding a second
transport, which is the likely cause. The authoritative result was in logcat:

```bash
adb -s 192.168.18.142:5555 logcat -d | grep -E "TestRunner: (run finished|failed:)"
```

This is the same false green the AGP task produces, from a different cause, and the same rule
answers both: **read `run finished: n tests, m failed` from logcat or the XML, never the exit code
and never the absence of dots.** Note that logcat's buffer on this phone is flooded by sensor
spam and rotates within a minute or two, so clear it with `logcat -c` before the run and read it
promptly afterwards.

Defects and gaps this gate caught, all fixed before it passed:

- **A monthly series on the 31st walked backwards permanently.** Chaining `plusMonths` clamps
  January 31 to February 28 and then inherits the 28th forever, so a rule about month ends
  silently became a rule about the 28th. Occurrences are now computed from the seed.
- **A daily recurrence wrote an empty weekday array**, violating the "weekdays only on weekly"
  CHECK, so every recurring create returned 500. It writes null now.
- **The parity harness did not know `GatheringAttendeeResource` names a target**, which silently
  excluded every `ViewGatheringArrival` case. The action-coverage assertion failed the build,
  which is exactly what it is for.
- **Three fabrications in the app's gateway** — `creator` and `addedBy` invented from
  `circleId`, and a `canEdit` that was `… || true`. The DTOs carry the real fields now and the
  detail route knows who is reading it.
- **A vacuous `require(… || true)`** in `Gathering`'s init: validation that could not fail.
- The sharing switch **always opened "off" while the grant was live**, and an attendee reading
  their own line saw **"not sharing their journey" while sharing**. Both were the app
  misreporting the person's own choice back to them.
- The attendee list fetched **each attendee's location grant** — a different consent about a
  different question — as a side effect of a shared context builder, and cost five queries per
  attendee. It now reads the rows the rule actually uses, once.
- Three unindexed queries the audit found, two of which run on a timer (V010).

**Three real emails were sent during this gate, and should not have been.** The full instrumented
suite was started while the local backend was running with `CIRAVA_EMAIL_PROVIDER=brevo` from
`local.env`. `CircleBackendDeviceTest` and `BackendIdentityDeviceTest` sign in for real, so three
live sends went out (`email.brevo status=201` at 20:31:32, :34 and :35 in
`$TEMP/cirava-backend.log`) before those tests failed for the reason they always fail on a real
provider: there is no `/v1/_local/mail` to read the code back from. **The failure arrives after
the send**, which is the wrong order, and the launcher's start-up warning had already said what
the provider was.

The repair is a guard rather than a resolution to be careful: `RequireMailSink.orFail` runs in the
`@Before` of all four sign-in device tests (`CircleBackendDeviceTest`,
`BackendIdentityDeviceTest`, `LocationCloudDeviceTest`, `PushDeviceTest`) and fails the suite
**before** the first sign-in unless `/v1/_local/mail` answers. That route is registered only when
the provider is the in-memory sink (`AuthRoutes.kt`), so its presence is an exact answer and not a
heuristic.

Verified in one direction only, and worth stating as such: the **pass-through** was executed —
the three guarded tests run green against the sink (`OK (3 tests)`). The **failing** direction was
not executed, because reproducing it means running a real-mail backend and trusting the untested
guard to stop the send. It rests on a code read (the route's registration condition) plus two
observed 404 envelopes from that backend. Whoever next runs against a real provider will exercise
it for real; until then, treat it as reasoned, not demonstrated.

Carried forward, stated rather than implied: reminders for **recurring** gatherings are not
sent (they need per-occurrence state, and V008's index excludes series explicitly); messaging
sync is still unbound and moves to Phase 16 (`docs/ROADMAP.md`); and the owner-only items from
the Phase 14 gate below remain open.

### Phase 14 gate — run 2026-09-25

| Suite | Result |
|---|---|
| `shared` | 282 tests, 0 failed |
| `app` unit | 321 tests, 0 failed |
| `backend` (Testcontainers) | 127 tests, 0 failed |
| Instrumented on the Xiaomi (`am instrument`, Wi-Fi transport) | **OK (126 tests)** |

Live legs confirmed the same day: the LAN path proven from the phone's own browser
(`{"status":"ok","components":{"database":"ok","redis":"ok"}}` from `192.168.18.50:8080` over
Wi-Fi, cable irrelevant — `infra/local/README.md`); V006 applied to real Postgres; one
controlled Brevo send returned `status=201` and Brevo's event API reported `delivered` with no
bounce, blocked or deferred event.

Defects this gate caught, all fixed before it passed:

- A trip could be **started but never ended**: `startedAt` was taken from the device unchecked,
  so a future timestamp made `ended_at >= started_at` unsatisfiable and every arrival returned
  500 — leaving the trip live with its shares open. Now bounded (±5 min skew, 24 h age) and the
  end is recorded as `max(now, startedAt)`.
- Three table CHECKs had **no service-side twin**, so a malformed report surfaced as a 500
  instead of a 400 naming the fault.
- Manual sign-in sent no email because the backend was running with the **sink**; the launcher
  now says so out loud (`infra/local/run-backend.sh`).

Open, owner-only: rotate the three credentials exposed in chat earlier; restrict the Android key
(package + SHA-1, APIs limited to Maps SDK for Android, Places API (New), Navigation SDK); and
for reliable sign-in mail, verify a real sending domain in Brevo with SPF and DKIM — the
effective `From` today is Brevo's own `brevosend.com` subdomain, not the configured address,
because a `gmail.com` sender cannot be DMARC-aligned from Brevo.

## The Phase 17 gate (Checkpoint I)

### The device suite

163 instrumented tests on a Xiaomi 24117RN76G over Wi-Fi, `OK (163 tests)` in 397 seconds, nothing
failed. Read from the runner's own summary in the `am instrument` output, never from the exit code —
`am instrument` prints its first class and exits 0 with nothing run if the app cannot start.

Two things had to be true first, and both have cost a run before:

- **The LAN backend has to be up, and it has to be the current build.** `CircleBackendDeviceTest` and
  its neighbours sign in for real against `http://192.168.18.50:8080`; with nothing listening they
  fail with "the backend is not reachable, so this suite cannot run", which is the assertion doing
  its job. Start it with `CIRAVA_EMAIL_PROVIDER=local bash infra/local/run-backend.sh` and confirm
  the sink answers — a `brevo` run sends real email before the suite goes red.
- **`./gradlew :backend:installDist` first.** The script runs the *installed* distribution, not the
  source. A stale dist is how the automation gate first reported 10/16: the routes it was testing had
  not been built yet, and four of the checks passed vacuously on the 404s.

### The two-device automation gate

`infra/local/automation-validation.mjs` — 19 checks, two real accounts, a real circle, a real rule
and a real event, over HTTP against a running backend. It is **not** two Android devices, and it says
so: it proves the server and the wire.

The property it exists for is that **a rule is an intent, never a grant**. So: the rule runs while it
is authorized; the member leaves; the trigger fires again; the rule does **not** act; and the stop is
visible rather than silent — the rule is still listed and it is off.

It found three real defects on its first green run, which is the argument for having it:

1. Nothing in the running server ever called `onFact`, so the "the rule actually RAN" check failed
   while every unit test passed.
2. Every recipient of a gathering fact shared one `factId`, so they collided in the execution key and
   the rule's own fact was refused as already executed.
3. `onMembershipEnded` had no caller, so a rule stayed enabled in a circle its owner had left.

A guard aborts the run if `/v1/automations` answers 404, because several checks ("nobody else can
read it") are trivially true of an address that is not mounted.

### The privacy audit

`infra/local/privacy-audit-automation.sh <backend-log> <backend-err> <logcat>` — automation rules,
execution records, driving summaries and the activity reading, which the Phase 12 and Phase 16 audits
predate. Every rule the validation script creates carries `ZZAUTOSENTINEL` in its action text, so a
hit is exact rather than heuristic.

It counts three outcomes, not two: passed, failed, and **NOT PROVEN**. An empty logcat capture makes
every device line read as a pass, so the scan checks first whether the capture holds any Cirava lines
at all and reports the device checks as unproven when it does not. It also asserts the sentinel *did*
reach `automations.definition` and that at least one rule actually ran — before Checkpoint H there
were no executions to audit, so every leak check would have passed over a feature that did not exist.

Result for this phase: the server half is clean (no rule text in the backend log, stderr, outbox,
execution records, Redis, audit tables or circle events; no coordinate in a rule definition, an
execution record or a driving summary; `latest_locations.activity` holds only known kinds, never a
half-written triple and never a confident `Cycling`). The **device half is NOT PROVEN**: MIUI switched
wireless debugging off after the instrumented suite, so no logcat could be captured. It is recorded as
unproven rather than clean.

### What the gate does not cover

The offline gate and the battery measurement both need the phone, and it dropped off the network
after the suite. Neither is claimed. The passkey hardware gate remains owner-blocked on an HTTPS
relying-party host (§7 of the plan).

## Closeout re-run (after the Phase 17 milestone)

Everything below was re-run against the tree at closeout, with the data each check needs actually
present, because a privacy scan over an empty database passes for the wrong reason.

### The harness, in the order it has to run

```bash
./gradlew :backend:installDist                       # the script runs the INSTALLED dist, not source
docker compose -f infra/local/docker-compose.yml up -d
CIRAVA_EMAIL_PROVIDER=local bash infra/local/run-backend.sh

CIRAVA_CHALLENGE_OUT=/tmp/challenge.txt \
  CIRAVA_BASE=http://127.0.0.1:8080 node infra/local/automation-validation.mjs   # 21 checks
bash infra/local/automation-revocation-gate.sh                                   # 10 row checks
CIRAVA_BASE=http://127.0.0.1:8080 node infra/local/two-account-validation.mjs    # 50 checks

bash infra/local/privacy-audit.sh            <log> <logcat>
bash infra/local/privacy-audit-messaging.sh  <log> <err> <logcat>
bash infra/local/privacy-audit-automation.sh <log> <err> <logcat> /tmp/challenge.txt
```

### Results

| Gate | Result |
|---|---|
| `shared:test` | **416**, 0 failures |
| `app:testDebugUnitTest` | **413**, 0 failures |
| `backend:test` | **290**, 0 failures |
| `automation-validation.mjs` | **21/21** |
| `automation-revocation-gate.sh` | **10/10** row checks |
| `two-account-validation.mjs` | **50**, 0 failed |
| Phase 12 privacy audit | clean — 0 coordinate pairs and 0 tokens in the backend log, 0 in outbox payloads, Redis holds only `rl:*` rate-limit keys, and `geography` columns exist only on `latest_locations` and `location_history` |
| Phase 16 privacy audit | no leak; **3 device checks NOT PROVEN**. Non-vacuous: 12 sentinel bodies in `messages.body`, 1 in `safety_sessions.note` |
| Phase 17 privacy audit | no leak; **2 device checks NOT PROVEN**. Non-vacuous: 1 sentinel rule in `automations.definition`, 6 `Executed` rows, 1 row in `webauthn_challenges` |
| lint | no errors or warnings |
| release / R8 | release APK built |
| instrumented Xiaomi | **not re-run** — wireless debugging is off (see the plan, §18) |

### What the closeout added to the audits

- **Passkey material.** The Phase 17 audit now takes the challenge the server actually issued (written
  out by the validation script) and looks for that exact value in the backend log, stderr, the outbox,
  the audit tables, Redis and logcat. It also checks for `attestationObject`, `authenticatorData`,
  `clientDataJSON` and `signature` keys in the logs, for a stored challenge with no expiry, for
  token-shaped values, for a labelled six-digit code, for a plaintext code column on
  `email_challenges`, and that no real Brevo send happened. All clean.
- **A third outcome.** Both the Phase 16 and Phase 17 scripts now report **NOT PROVEN** for a device
  check when the capture holds no Cirava lines, and exit non-zero for it. Before this, the Phase 17
  script read an empty capture as a pass and the Phase 16 script read it as a leak — opposite errors,
  both of which teach a reader to ignore the scan.
- **Row-level revocation.** `automation-revocation-gate.sh` reads Postgres rather than the API:
  the rule row still exists, `enabled` is false, the version did not move, there is exactly one
  `Executed` row and none after the rule was disabled, the owner has no active membership, and
  re-inserting an execution row is refused by the primary key. Its first version flagged
  `36.661980800` — the fractional seconds of an ISO timestamp — as a coordinate, so it now strips
  timestamps and requires a *pair* of decimals, which is the project's definition.
- **The pass itself.** `AutomationFactSourcesTest` gained a case that drives the real five-minute
  maintenance pass rather than calling `publishGatheringFacts` directly, because the wiring between
  the two was the last uncovered link of exactly the kind this phase kept finding. It needs two
  `TestInfra.app` blocks: the first request of a block starts the application, so data created inside
  a block is always too late for that block's own first pass.

## Second closeout pass: the device gates, run (2026-10-05)

The phone came back on the network, so the three gates §18 of the plan recorded as unrunnable were
run. Nothing in the earlier sections was edited into a pass; this is a separate record.

### The offline gate

```bash
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest
adb -s <wifi> install -r -t app/build/outputs/apk/debug/app-debug.apk          # install over Wi-Fi
adb -s <wifi> install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
bash infra/local/offline-gate.sh <serial>        # four phases, Wi-Fi off and on between them
bash infra/local/offline-gate-rows.sh            # the server half: exactly-once, in rows
```

`OfflineGateTest` is four `@Test` methods run as four separate `am instrument` invocations, because
the thing being proved is that a queued send survives the app's process dying and a single test
cannot survive its own process. The script is the part that has to happen between them — Wi-Fi off,
`am force-stop`, Wi-Fi on — and it waits for a **validated** network rather than an associated one,
since MIUI reports Wi-Fi "enabled" well before it has a route and a phase that starts in that window
fails on backend reachability, which looks exactly like the offline behaviour being tested.

Steps 1–5 pass. Steps 6–8 are **blocked, not failed**: nothing in the app ever calls
`POST /v1/circles/{id}/conversation`, so the server has never heard of a conversation the phone
opened and every message into one is correctly refused. See plan §19.

### The battery measurement

```bash
bash infra/local/battery-probe.sh <serial> <minutes-per-condition> [A B C D]
```

Four conditions: **A** the app force-stopped, **B** the app in the foreground collecting nothing,
**C** `ForegroundUse` collection, **D** real continuous sharing with the app in the background. B, C
and D are held by `BatteryHoldTest`, which is skipped unless the run passes `-e holdMinutes N`, so
the ordinary suite's count does not move.

Three things about this harness are deliberate and a reader should not have to reverse-engineer them.

- **The counters are reset inside the app's process**, through `UiAutomation`'s shell, once the
  condition is established. Resetting from the script instead would have counted condition D's two
  sign-ins, circle, invitation, confirmation and grant — all HTTP, all this uid — as the cost of
  sharing.
- **The run is detached** (`am instrument -r`, no `-w`) and its report read back from logcat. `-w`
  blocks on the adb transport for the whole hold, and a Wi-Fi drop at minute nine threw away a
  twelve-minute measurement that had already finished on the phone. `BatteryHoldTest` therefore logs
  a `begin` marker, because otherwise "the log says nothing yet" and "the run never started" are the
  same observation and `am instrument` exits 0 for both.
- **The number is modelled, per-uid, and not a percentage.** It is Android's own power model over
  this uid's measured CPU, sensor and radio time. The phone is on USB power for adb, so its level
  cannot fall; `dumpsys battery unplug` only makes the framework accumulate as though it had. A
  percent-per-hour figure needs the phone physically unplugged for long enough that a whole percent
  is small against the change, and that needs a person.
- **The per-uid number includes the display.** `batterystats` charges screen energy to whichever uid
  is in front, which is the opposite of what this document first said. Over twelve minutes condition
  B reported `UID u0a403: 45.9 ( screen=45.9 … cpu=0.0668 … )` — so the headline figure is the
  screen and the app's own work is the `cpu=` term. Read the three-way split the report prints
  (total, screen, app's own); only the app's own cost compares a foreground condition with a
  backgrounded one. One-minute pilots carry no `screen=` term at all, which is how the mistake
  survived until a long enough window.

The screen is left **on** for all four conditions: turning it off takes wireless debugging with it on
this device. Doze and app standby are therefore in none of the measurements, and the overnight cost
of continuous sharing is bounded below by condition D rather than measured by it.

Two of the five conditions the brief names are not separate measurements, and the reason is
structural rather than a shortage of time:

- **Automatic activity classification.** `LocationCloudService.send` calls `classify(sample)` inline,
  on a sample the upload already held. There is no separate timer, sensor, wake-up or request to
  measure; condition D includes it, and switching it off would mean removing it from the product.
- **Automation idle and evaluation.** The app schedules nothing periodic at all — no `WorkManager` or
  `AlarmManager` dependency, no `JobScheduler`, no `setExact`/`setInexactRepeating`, no receiver in
  the manifest. Rules are evaluated server-side; the phone's part is creating one and reading its
  history from a screen a person has open. Its idle cost is condition B.

Navigation and an active trip are not a separate condition either: `SamplingPolicy` gives
`ForegroundUse` and `ContinuousSharing` the same plan, so condition C *is* the navigation cadence.

## Phase 18 gate — run 2026-10-29, tree `1be756e`

Everything below ran against one tree, on the rebuilt machine, with the backend started from a fresh
`:backend:installDist` and its logs in a fresh directory so the privacy scans cover exactly this run.

| Gate | Result |
|---|---|
| `shared:test` / `app:testDebugUnitTest` / `backend:test` | **443 / 440 / 333**, 0 failures, 0 errors (JUnit XML, cleared result directories) |
| `automation-validation.mjs` | **21/21** |
| `two-account-validation.mjs` | **50**, 0 failed |
| `automation-revocation-gate.sh` | **10/10** row checks |
| `contact-alert-validation.mjs` (R9) | **4/4** |
| `checkin-automation-validation.mjs` (18-E) | **7/7** |
| Instrumented, Xiaomi 24117RN76G (Android 15) | **175 started: 166 passed, 0 failed, 9 skipped by assumption.** The runner prints `OK (175 tests)`, which counts assumption skips as passes; the per-test status codes are the record. Installed APK md5s matched the build outputs |
| Offline gate (`offline-gate.sh` + `offline-gate-rows.sh`) | **all four device phases and all server row checks passed** — the first complete pass; steps 6–8 had been blocked by gap B |
| Phase 12 privacy audit | 0 coordinate pairs / 0 tokens in backend log and app logcat; 0 in outbox; Redis only `rl:*`; coordinates only in `latest_locations` and `location_history` (1 row) |
| Phase 16 privacy audit | no leak, **device half proven** (logcat 0); non-vacuous: 3 sentinel bodies in `messages.body`, 1 in `safety_sessions.note` |
| Phase 17 privacy audit | no leak, **device half proven** (354 Cirava logcat lines, 0); non-vacuous: 1 sentinel rule |

The nine skips, each deliberate and each with its own harness: `OfflineGateTest` ×4 (run by the
offline gate above), `BatteryHoldTest` ×3 (`-e holdMinutes N`), `LocationProviderBenchmark` ×1
(`-e benchmark true`), and `AndroidDeviceInteractionSourceTest.screenTurningOn…` ×1, which needs a
person to unlock a phone with a secure keyguard.

The device prerequisites were applied as this file documents (app-op 10021, permission grants,
`stay_on_while_plugged_in 7`, restored afterwards to the phone's own `15`). Installation used
`infra/local/install-debug.sh`: on this phone `adb install`/`adb push` report success and leave no file.

**Not covered by this gate:**
- No live scan for emergency-contact phone numbers in logs (covered only by the backend test
  "no phone number or message body reaches the log"; this run created no phone-bearing contact).
- `offline-gate-rows.sh`'s per-message `conversation_changes` check fell back to a total (16 rows) —
  the column shape it expects has changed; the check needs updating to be per message again.
- Trip watching and route deviation on the device: they need the Maps key to accept the new debug
  SHA-1, and a real journey.
- Real push (FCM) and SMS: no credentials on this machine.
- Battery condition D (moving, background, continuous sharing) remains unmeasured.

### Lint and release, same day (tree `7bf63be` + the two lint fixes below)

| Gate | Result |
|---|---|
| `:app:lintDebug` | first run **0 errors, 2 warnings**: `ModifierParameter` in `AutomationBuilderScreen` (from Phase 17, an optional `places` ahead of `modifier`) and `UseKtx` in `ContactAlertSync` (this recovery). Both fixed; re-run **"No issues found."** |
| `:app:assembleRelease` | **`minifyReleaseWithR8` ran; `app-release-unsigned.apk` 58.8 MB** (debug: 126 MB). Unsigned: no release keystore on this machine |

Docker, the backend and every JVM daemon were stopped first, per "Memory" above; the run took 34 minutes.

What keeps a release build off the developer's LAN backend: the release `network_security_config`
forbids cleartext, and `BackendAddress` refuses a non-HTTPS URL outside a debug build. Two caveats a
release owner must know: the refusal is a `require`, so a release built with a developer
`local.properties` **crashes at start** rather than saying it is unconfigured; and the LAN address is
still compiled into that APK's `BuildConfig`. A real release sets `CIRAVA_BACKEND_BASE_URL` to the HTTPS
host (Phase 22).

## Phase 19 — the assistant (2026-10-29)

Design: docs/adr/0049. Counts are read from the JUnit XML reports, not from exit codes.

| Suite | Result |
|---|---|
| Backend, whole suite (Testcontainers: PostGIS 17-3.5, Redis 8.4) | **352 / 352**, 0 skipped (was 333; +15 `AssistantFlowTest`, +4 `AnthropicAssistantModelTest`) |
| `MigrationsTest` (now 21 migrations, V021 `assistant_tool_calls`) | 7 / 7 |
| Shared | 443 / 443 |
| App unit | **451 / 451** (was 440; +11 `AssistantViewModelTest`) |
| `lintDebug` | No issues found |
| `assembleDebug` | built |

What the new suites prove:

- `AssistantFlowTest` (real services, scripted model): tools read as the asker (a member who did not
  share appears as `NotShared`); coordinates, accuracy and every raw account id are absent from what
  the model receives while the cards carry the exact coordinates; a non-member's question never
  reaches the model; an unknown tool is refused and audited as `unknown`/`invalid`; an answer with no
  tool call is `grounded=false`; a proposed task exists only after its own asker confirms it, once,
  and not after 10 minutes; a past due time is sent back to the model and nothing is stored; the loop
  stops at 6 rounds with fixed wording; history must alternate and end with the person within limits;
  20 questions per hour then 429; provider failure is 503 and a refusal is reported as one; the system
  prompt and tool list are identical across people and circles; the audit table has no content column.
- `AnthropicAssistantModelTest` (a local HTTP stand-in for the Messages API — no key exists, so **no
  real provider call has been made**): the request carries the model, `max_tokens` 16000, effort `low`,
  a cached system block, strict tools with `additionalProperties: false`, and no sampling parameters,
  `tool_choice` or `thinking`; the tool turn is replayed with its reasoning block's signature
  unchanged; tool results go back as `tool_result` blocks; `refusal` and `max_tokens` map to Refused
  and Truncated; a 529 becomes a provider failure whose message does not contain the key.
- `AssistantViewModelTest`: no assistant without a backend or provider and nothing sent; labels and
  zone go with a question; only answered exchanges are sent back (turns always alternate) and within
  the limit; a not-configured refusal switches the screen; a suggested task is added only by the tap,
  once; the alert card says emergency services were not contacted; a location card shows age and
  caveats and no coordinate.

Live check, 2026-10-30, tree `51f26ef` (after a reboot fixed Docker Desktop's WSL engine):

- `node infra/local/assistant-validation.mjs` against the LAN backend: **6/6** — status says unavailable,
  asking is 503 `AssistantNotConfigured` with no answer text, unauthenticated is 401. The live database
  is at V021 and `assistant_tool_calls` is empty (nothing was asked of any model).
- On the Xiaomi over Wi-Fi (no USB forwarding): the circle screen shows "Ask about this circle"; it opens
  "Ask about Offline gate", which read `/v1/assistant/status` from the backend (200) and shows "The
  assistant isn't set up on this server" with no text box; Back returns to the circle.
- **Not device-verified:** an answered conversation, its cards and the "Add this task" confirmation —
  they need a configured provider (an Anthropic key, which costs money and is the owner's decision).
  They are covered by `AssistantViewModelTest` and `AssistantFlowTest` only.

## Phase 20 — calls (2026-10-30)

Design: docs/adr/0050.

New suites: `CallFlowTest` (backend, 11 — real HTTP and the realtime socket over Testcontainers) and
`CallControllerTest` (app, 12 — scripted gateway and media, virtual time). Whole-suite counts are in
the run below.

Whole run on the committed tree: backend **363 / 363** (was 352), shared 443 / 443, app **463 / 463** (was 451), `lintDebug` no issues, `assembleDebug` built (APK 175 MB with WebRTC's four ABIs).

What they prove: a call rings only the other member of the direct conversation; each description
reaches only its reader and none survives the end (checked in the stored row); the outbox payload and
push plan carry the call id and recipient only; Missed at 45 s (dated when it became true), Lost after
60 s without heartbeat, both on read and by upkeep; cancel/decline/end/failed are each their own state
with who ended it; busy and idempotent start; only direct conversations; malformed descriptions
refused; 30-day history; no ICE servers by default and coturn-style TURN credentials when configured.
On the phone side: "Connected" only after the peer connection reports connected; media failure and a
20 s connect timeout end the call as "couldn't connect" and tell the server; a ring is re-read every
2 s so a lost frame cannot leave a phone ringing; a drop is "Reconnecting…" and keeps the call's start.

On the device (Xiaomi, Wi-Fi, no USB forwarding; second endpoint `infra/local/call-peer.html` served by
`call-peer-server.mjs`, a browser on the PC sending a synthetic tone and test pattern):

| Check | Result |
|---|---|
| Phone → browser, audio | Connected; browser received 24 KB / 390 packets of the phone's microphone; phone showed "Connected" only after its peer connection did |
| Mute on the phone | inbound audio energy at the browser stopped growing (0 gained over 3 s; level 0) |
| Browser hangs up | phone: "They ended the call"; server row Ended, ended_by the browser account, both descriptions null |
| Browser → phone, audio | first build: the phone's answer had no candidates and the phone reported "Couldn't connect" after 20 s (honest, but a defect); fixed (ADR 0050 findings) and re-run: Connected, 2 candidates gathered, phone playing the call (`USAGE_VOICE_COMMUNICATION`, Cirava owns audio mode) |
| Phone → browser, video | after the gathering fix: Connected; browser decoded 281 frames at 480×270 from the phone camera; the phone rendered the browser's live test pattern and its own preview (screenshot kept locally) |
| Camera off on the phone | frames decoded at the browser: 90 in 3 s before, 0 after |
| Permissions | the camera prompt appeared at the moment of the video call, not before |
| Without a relay | both screens said so: "connects only if both phones can reach each other directly" |

Not verified: two phones (only one exists here), calls across networks (no TURN), background ringing
by push (no FCM credentials), the full-screen notification on a locked phone, and long-call behaviour.

## Phase 21 — data rights (2026-10-30)

Design: docs/adr/0051; inventory `docs/privacy/data-inventory.md`.

New suites: `PrivacyFlowTest` (backend, 6), `OutboxRetentionTest` (backend, 1), `PrivacyViewModelTest` (app, 4).
Whole-suite counts: backend 370 — the full run passed 369 and failed `AccountLifecycleTest`, which pinned ADR 0033's `AccountDeleted` outbox event; ADR 0051 supersedes that clause on the record, the test now asserts that no event names the deleted account, and the account and privacy suites were re-run (4/4, 7/7); shared 443 / 443; app **467 / 467** (was 463); `lintDebug` no issues.

What they prove:
- **The inventory is the schema.** The set of tables in the migrated database equals the set the inventory
  lists; a new table fails the build until it is classified.
- **The export is the person's own.** Their messages and not the other person's; their latest location;
  contacts they listed and people who listed them; both directions of location consent; who viewed
  their location; none of: token or code hashes, push tokens, passkey material, call descriptions.
- **Deletion is proven.** After the grace period and the purge, every uuid/text/jsonb/array column of
  every table is searched for the account's id and email. The first run found ten columns no foreign
  key reached (outbox events and payloads, idempotency scopes and stored responses, sign-in challenges,
  circle creator and events, conversation creator and pair key); they are now scrubbed at purge and the
  run finds none. The other person's messages remain.
- Within the grace period nothing is deleted and signing in again cancels it; the outbox prunes
  delivered events after 7 days and dead letters after 30 (before this, delivered events were kept
  forever); five exports per hour.

On the device (Xiaomi, Wi-Fi): Account → Privacy & data showed the server's counts for the signed-in
account (2 messages, 6 calls — matching the database exactly) with each kind's retention; Download my
data opened Android's save dialog and wrote `cirava-data-2026-10-30.json` (9.4 KB, 36 sections, the
account's real rows, no hashes or tokens) to Downloads, and only then said "Your data was saved.";
Delete my location trail asked for confirmation, the server answered 204, and only then did the screen
say it was deleted.

Not verified: deletion executed against the live device account (it would destroy the test data the
other gates use; the backend suite proves it on a test account instead); the policy drafts are not
reviewed by a lawyer.

## Phase 22 — production hardening (2026-10-30)

Details and figures: `docs/ops/drills.md`. Summary:

- Release build: the LAN address occurs 0 times in the release APK and bundle (it did before, and the
  release crashed at launch on it). `releaseCheck` (the release as shrunk, installed beside the debug app)
  on the Xiaomi: onboarding, email sign-in, circles, Privacy & data all work under R8; **a video call
  crashed the process** (WebRTC JNI reached classes R8 had renamed); keep rules added; re-run: connected,
  152 frames decoded at the browser, 0 crashes.
- Failure drills 11/11 (after fixing database outages answered as 500 → now 503 with Retry-After).
- Restore drill: identical row counts (50 tables, 519 rows) and a working sign-in on the restored
  database, 24.5 s — after fixing a documented procedure that left the restore unreadable.
- Idempotency: a 60-second lease replaces a 24-hour lock after a crash (`IdempotencyTest`).
- Load: 9,315 requests, 0 failed; the start-of-session commit on the same machine is within ~6 %.
- Accessibility (automated, on the phone): 12 screens, every control labelled, every target ≥ 48 dp.

New tests: `DatabaseUnavailableTest` (2), one `IdempotencyTest` case. Whole-suite counts on the committed tree: backend **373 / 373** (was 370), shared 443 / 443, app 467 / 467, `lintDebug` no issues; release APK, bundle and `releaseCheck` built with R8.
