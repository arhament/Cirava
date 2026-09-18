# ADR 0031 — The shared domain module and one authorization authority

**Status:** Accepted (implemented in Phase 11a)
**Date:** 2026-09-18

## Context

Phase 11 adds a backend that must decide identity, membership and every protected
operation with final authority. The largest risk in that step is a *second*
authorization model — rules re-expressed in SQL, security rules or a hand-copied
Kotlin file — that drifts from the one the app has proven over ten phases. Ten phases
of domain code (`app/…/domain`, 74 files) already import nothing from `android.*` or
`androidx.*`; the only thing keeping them inside the Android module was the module
boundary itself.

## Decision

1. **A `shared/` Gradle module holds the portable core**, compiled once for the
   Android app (`app` → `implementation(project(":shared"))`) and for the Ktor backend
   (Phase 11b onward). It contains identifiers and value objects, state machines and
   their transition tables, policies (session, sampling, freshness, retention, message
   validation, notification decision, driving evidence), domain events, outcome and
   error types, and the one `PermissionEvaluator` with its `AuthorizationContext`.
   Package names are unchanged (`com.cirava.app.domain.*`, `com.cirava.app.core.security`)
   so the move is a relocation, not a rewrite; a rename to `com.cirava.domain` is a
   later, mechanical change if the platform grows a second client.
2. **What stays in the app**: everything with IO or a platform edge — repository and
   gateway interfaces (`Flow`-based ports), services (client-side orchestration under
   Hilt), event adapters, codecs for on-device files, presentation models and copy,
   `LocationTelemetry`'s consumers, and every `data/`, `features/`, `core/navigation`
   type. Two files were split at the model/port line (`OwnLocationState` and
   `EnginePhase` out of `LocationRepository.kt`; `NotificationPreferences` and
   `QuietPeriod` out of the store file; `DrivingRecord`/policies out of
   `DrivingRepository.kt`; `MessagingOutcome`/`RetryPolicy`/`MessagingEvent` out of
   `MessagingRepository.kt`).
3. **Portability is enforced by the build.** `:shared:verifyPortable` (wired into
   `check`) fails on any import of `android.*`, `androidx.*`, `javax.inject`, `dagger.*`,
   `io.ktor`, `kotlinx.coroutines`, JDBC or an ORM. The shared module has no runtime
   dependencies beyond the Kotlin standard library and `java.time`.
4. **Kotlin/JVM now, KMP-ready, not KMP.** Evaluated Option A (Kotlin Multiplatform)
   against Option B (a plain JVM module): the domain uses `java.time` in 32 files plus
   `UUID`, `SecureRandom` and `Base64`; a KMP target would need `kotlinx-datetime` and
   `expect/actual` for each, which is a domain rewrite with no consumer today (no iOS
   or web client is planned before Phase 22). AGP 9.4's built-in Kotlin also makes the
   KMP-Android library integration a moving target. Option B is chosen; the migration
   path is documented: replace `java.time` with `kotlinx-datetime`, abstract random and
   Base64 behind `expect` declarations, then switch the plugin. Nothing in the module
   makes that harder later.
5. **The evaluator is the contract, and the contract is data.** `PermissionEvaluator`
   was already a pure function of `(subject, action, resource, AuthorizationContext)`
   with no IO; it is unchanged. What is new is `AuthorizationGolden` (shared test
   fixtures): a table of complete contexts and the decision each must produce, one
   case per rule, every `Action` covered, plus a stable `fingerprint()` of all
   decisions. The shared module asserts the table against the evaluator; the backend
   (11b/11d) asserts the same table against contexts it builds from database rows.
   A decision can only change by editing the table — a deliberate product change —
   never by drift.
6. **The server's answer is final.** The app keeps evaluating locally for
   responsiveness and honest offline states; every remote operation is re-decided by
   the backend with the same function over authoritative state, and the app treats a
   server denial as the truth.

## Consequences

- `app` compiles and behaves identically; 218 JVM tests moved with the code and pass in
  the new module, 235 remain in the app, the full device suite is unchanged.
- Cross-module Kotlin forbids smart casts on public properties of another module;
  four call sites gained a local `?.let`. No semantic change.
- The backend can be written against the exact types the app uses, with the golden
  table as its acceptance test for authorization.
- Test fixtures are published with `java-test-fixtures`; the backend's tests depend on
  `testFixtures(project(":shared"))`, never on the app.
