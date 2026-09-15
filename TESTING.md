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
