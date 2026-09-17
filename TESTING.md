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
./gradlew testDebugUnitTest
```

Fast, no device. Domain logic (`domain/`), palette contrast guards, and any ViewModel
logic live here.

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

Instrumented (`CircleFlowTest`): the real ViewModel, services, evaluator and
repository driven through the real screens on the Xiaomi. Only identity is a test
double (`testing/TestIdentity`), because sign-in requires a backend. Covers create →
detail as owner with the evaluator's reasons rendered, temporary circle ending, the
honest invitation screen (create link, cancel, no token shown), disabled create until
the name is valid, dissolve, and the honest "what is shared" area.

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

**Tile rendering is not yet hardware-verified.** No key is configured on this build; the
adapter compiles against maps-compose 8.3.1 and the no-key state is the verified one.
When a restricted key is placed in `local.properties`, the same suite exercises the
`Available` branch, and camera/marker rendering should be walked by hand.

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

**2. The phone must be awake and unlocked.** USB installs fail with
`INSTALL_FAILED_USER_RESTRICTED` when the screen is off, and a 60-second screen timeout
will darken the display mid-run. For test sessions, enable Developer options → *Stay
awake* (`adb shell settings put global stay_on_while_plugged_in 7`).

Diagnosed 2026-09-15: with op 10021 at `ignore`, `CiravaNavHostTest` hung for 400s+ and
was killed; with it at `allow`, it passes in ~2s, repeatedly.

**AGP 9.4 false green:** `connectedDebugAndroidTest` returned exit 0 while its runner
logged `AndroidTestRunner failed ... INSTALL_FAILED_USER_RESTRICTED` and no test ran.
Confirmed with the exit code captured directly, not through a pipe. Read the XML.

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
