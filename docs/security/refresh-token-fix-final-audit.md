# Final audit: refresh-token lost-answer fix

- **What was audited:** branch `claude/nostalgic-lederberg-5d1edc`. The fix is commit `87e408b`, on top of master `d5aebab`. This audit adds tests and this report; it changes no production code. The fixes for its findings came in the next commit and are summarised under "Fixes".
- **Date:** 5 Dec 2026.
- **Background:** the incident and the fix are described in [2026-12-refresh-reuse-signout.md](2026-12-refresh-reuse-signout.md).
- **Scope:** the server's session refresh, migration V033, and the app's `BackendIdentityRepository` and its callers.
- **How:** code reading, plus tests. Nothing was deployed or merged, and no production data or phone was touched.

## Fixes (added 5 Dec 2026, after the audit)

Every finding below was then fixed on the same branch, in the commit after `30c5e8e`. The findings are left as written; this table says what changed. Nothing was deployed or merged, and no production data or phone was touched.

| Finding | Status | What changed | Tests |
|---|---|---|---|
| M1 device ID is not a proof | **Fixed** (for sessions with a key) | The app makes an EC P-256 key in the Android Keystore for each device ID (`KeystoreDeviceKeyStore`) and sends its public half with the sign-in (`X-Cirava-Device-Key`). Every refresh carries an ECDSA-SHA256 signature over `"cirava-refresh-v1\n{deviceId}\n{refreshToken}"` (`X-Cirava-Refresh-Proof`, `RefreshProofs.message`, shared by both sides). A refresh of a bound session without a valid signature, current or retired token alike, revokes it (`key_mismatch`). A session made by today's app has no key; it is bound on its first refresh from the updated app that offers a key with a valid signature. A malformed key at sign-in is a `400`. | `RefreshHardeningTest` (7 key tests), `DeviceKeysTest`, app `M1 -` tests |
| M2 replays unbounded | **Fixed** | A lost-answer retry is refused once the retired token's own expiry has passed (`previous_refresh_expires_at`, never moved by a retry; for rows retired before V034, `refresh_rotated_at + 30 days`). More than 20 retries in a row revoke (`refresh_replay_limit`); an ordinary rotation resets the count. Each retry is logged (`session.refresh_retried`, session id and count only). | `RefreshHardeningTest` (cap, count reset, own expiry, legacy rows) |
| M3 only one retired token remembered | **Fixed** | Every refresh token a session rotated away is kept as a hash in `retired_refresh_tokens` (V034). One presented again revokes the session (`refresh_reuse`). Entries older than the refresh lifetime are pruned on the next rotation: such a token would have expired anyway. Tokens replaced by a lost-answer retry are not kept: nobody ever held them. The table is in `docs/privacy/data-inventory.md`. | `RefreshHardeningTest` (history revokes, pruning); `RefreshAuditTest` and `RefreshRetryTest` updated: a two-generations-old token now revokes |
| M4 forced refresh signs the phone out | **Fixed** | `access(force = true, used)` returns `Offline` when the refresh hands back the very token `used`. | app `M4 -` test (409, 429, 503, no answer) |
| L1 refusals invisible | **Fixed** | A `409` writes a `RefreshRefused` audit entry (shown in Security history as "An old sign-in credential was refused") and a log line. | `RefreshHardeningTest` (history entry) |
| L2 no backfill | **Fixed** | V034 confirms a live session whose `last_seen_at` is after its last rotation: proof the pair reached the phone. Sessions without that evidence stay unconfirmed, so a phone stuck mid-retry at deploy time is still not revoked. | Migration runs in every backend test; no separate test |
| L3 sign-out during a refresh | **Fixed** | Sign-out waits up to 5 s for a refresh in flight, then logs out with the newest token. A logout refused as expired or unknown is retried once after a refresh. The whole server step is capped at 10 s; the local sign-out always happens. Device keys are deleted on sign-out and on any server verdict. Found while testing this: a sign-out before anything had read the stored session (right after launch) never told the server at all; it now reads the store first. | app `L3 -` tests (3) |
| L4 exception reaches callers | **Fixed** | `exchange` turns anything unexpected into `Offline`: no caller gets an exception, nothing is decided about the session. | app `L4 -` test |
| I1 rollback untested | **Tested** | A test runs Flyway exactly as `Db.migrate` does, with only migrations 001–032, against a database at 034: it validates and runs nothing. All new columns are nullable or have defaults. | `MigrationsTest` |
| I2 `toString` prints tokens | **Fixed** | `SessionGrant`, `RefreshRequest` and the app's `RefreshProof` print `<redacted>`. | app "wire types never print their tokens" |
| I5 realtime socket | **Fixed** | The socket checks `SessionService.isLive(sessionId)` on each client frame instead of the access token it opened with. Sign-out, expiry and locking still close it. | `RealtimeFlowTest` (outlives its token, ends with the session) |
| I6 cause inferred | Unchanged | Cannot be fixed after the fact. | — |

**What the fixes do not cover.** These are stated plainly rather than solved:

- **Code running as the app on the phone can still use the key.** The Keystore stops the key being copied off the phone, not being used on it. Proof of possession turns "a copy of the tokens anywhere" into "control of this phone".
- **Binding on first refresh is trust-on-first-use.** For a session made before keys, whoever refreshes first with a key binds it. If that was a thief, the phone's next refresh fails the signature and the session is revoked: the same signal the unbound session gives today, no weaker. New sign-ins are bound from the start.
- **A lost key ends the session.** If the Keystore loses the key while the tokens remain (rare: both live in the app's own storage and go together), the next refresh cannot be signed and the server revokes with `key_mismatch`, which shows as a reuse event in the history. The person signs in again. A key that exists but cannot sign at that moment holds the refresh back instead (tested), so a passing Keystore error does not cause this.
- **Rollback after the app ships keys.** The previous backend ignores the headers, so while rolled back, refreshes are not checked for a signature and the V034 columns are not maintained. After rolling forward again, `previous_refresh_expires_at` and `refresh_replays` can be stale for sessions rotated meanwhile: a lost-answer retry may then be refused as expired (the phone shows "expired", the server revokes nothing) or reach the cap sooner. Bound keys are kept and enforced again.
- **Not established, unchanged:** production Postgres logging settings (I2); behaviour on a real phone. In particular, `KeystoreDeviceKeyStore` runs only on Android and is covered here by a software fake: run the instrumented suite on a phone before release.

## Recommendation

**APPROVE**, with the conditions below. The server and the app are approved separately. Deploy the server first.

This is not approved because the tests pass. It is approved because:

- No finding is Critical or High.
- Production today has two defects, and the fix removes both:
  - It falsely revokes phones whose refresh answer was lost. That stops location sharing without telling anyone.
  - For 60 seconds after a rotation, anyone presenting the retired token gets a fresh pair, even when the new pair is already in use.
- What the fix gives up is limited and documented in M2. It needs a stolen refresh token, and any attacker who can steal one can steal the current one too.

Conditions:

1. The owner approves the production deploy, as always. Take a database backup before V033.
2. Deploy order: server first, app later. The installed app copes with the new server: it treats a `409` on refresh as temporary and keeps its tokens. Most of the protection comes from the server change alone.
3. Rehearse rollback once, locally or on the standby (I1).
4. Fix M4 before or in the same app release that ships the app half.
5. Track M1 to M3 as follow-up work. They are design limitations, most of them older than this fix. They are not regressions that block it.

*Update after the fixes:* conditions 4 and 5 are met on this branch (see "Fixes"). The fixes add migration V034, so condition 1's backup covers V033 and V034 together, and the deploy order still holds: the server first, then an app that sends device keys. Run the instrumented suite on a phone before that app release. The fixes have not been re-audited by anyone else.

## Threat model and device binding

**What is protected.** A session is bound to one install. It has an access token (15 minutes) and a refresh token (30 days, renewed on each rotation). Both are 256-bit random values. The server stores only their SHA-256 hashes (`Tokens.hash`). The app keeps them in an AES-GCM file under a non-exportable Android Keystore key (`KeystoreCredentialStore`). Cloud backup and device transfer both exclude that file (`allowBackup=false`, `data_extraction_rules.xml`). Every request is checked against the database, so a revocation takes effect immediately.

**Who the attacker is.** Someone who has obtained a copy of a refresh token. Realistic ways are:
- running code as the app's own user on the phone (malware on a rooted phone, or a compromised build);
- getting at process memory;
- a leaked HTTP response, for example through a TLS-intercepting proxy the user installed.

A database leak gives only hashes, which can't be turned back into tokens. An attacker who can do any of the above can also take the *current* token. So refresh-reuse detection is a way to *notice* a copy and kill the session, not a barrier against getting in.

**Device binding is not cryptographic.** The app makes up a random 24-byte `deviceId` at sign-in. It is stored in the same encrypted record as the tokens. The server returns it in every `SessionGrant` and lists it in `GET /v1/sessions` for all of the account's devices. The checks that say "same device" in `SessionService.refresh` and `rotate` (`Sessions.kt`) only compare this client-supplied string. An attacker who has the refresh token from the phone or from a grant response has the device ID as well. **The code cannot establish that a refresh comes from the original phone.** Whenever this audit says "same device", it means "presented the same device ID".

## Findings

### Critical
None.

### High
None.

### Medium

**M1. "Same device" is a client-supplied identifier, not a proof.**
- Where: `Sessions.kt`: `SessionService.refresh` (the same-device branches) and `rotate` (the mismatch check). Also the contract types `SessionGrant.deviceId` and `SessionSummary.deviceId`.
- The new rule leans on this check more than before. A retired token whose successor is unused is accepted again only from the same device ID, and a stale caller gets `409` only from the same device ID. Neither check stops an attacker who has the token, because the attacker has the device ID too.
- This is not new: the original 60-second retry had the same assumption.
- Recommendation: bind sessions to a key pair in the Android Keystore that is registered at sign-in, and have refresh requests signed with it (proof of possession, like DPoP). Until then, treat the device check as protection against careless copying only.

**M2. A retired token is accepted for as long as its successor is unused, not just for 60 seconds.**
- Where: `SessionService.refresh`, the unconfirmed branch, and `rotate(retirePresented = false)`.
- While nobody has used the new pair, the retired token:
  - can be presented any number of times, and each time gets a new pair;
  - kills, on each presentation, the pair issued last, which may have been delivered to the phone but not yet used;
  - leaves no audit entry or log line;
  - pushes `refresh_expires_at` 30 days ahead on each presentation (`rotate` sets `now + refreshTokenTtl`), so it never expires while unused.
- When the window is open:
  - Normally only for the moment between a refresh and the call it was made for. The app refreshes only on the way to a call.
  - For longer when that call fails (offline) or the answer is lost. In the lost-answer case the phone itself holds only the retired token, so the server cannot tell the phone and a thief apart. That is the trade the fix makes.
- The detection that remains:
  - Once anyone uses the new pair, the retired token can never get credentials again: `409` within 60 seconds, revocation after that (tests below).
  - If a thief uses the new pair, the phone's next refresh revokes the session.
- Recommendations:
  1. Keep the retired token's own expiry and refuse replays past it (store `previous_refresh_expires_at`, and don't extend it on a replay).
  2. Record a `RefreshRetried` audit or log event, without tokens.
  3. Optionally cap replays per rotation.

**M3. Only one retired token is remembered, so older tokens are refused but not detected.** (Older than this fix; it matters more alongside M2.)
- Where: `SessionService.refresh`. It looks up only `refresh_token_hash` and `previous_refresh_token_hash`; anything else gets `Denied(null)`.
- A thief who refreshes twice (once with the stolen token, once with the token that returned) pushes the victim's token out of memory. The victim then gets a `401` with no reason and is signed out on the phone. The server records no `RefreshReuseDetected` and does not revoke the session, and the thief keeps a live session.
- Test `RefreshAuditTest` "once its successor is used a retired token never yields credentials again" pins the safe half of this: a two-generations-old token never gets credentials. It also records that the token is not recognised as reuse.
- Recommendation: keep each session's chain of retired hashes (a token-family table) and revoke when any member of the chain comes back.

**M4. (App) A forced refresh that fails without a verdict can sign the phone out on the phone.**
- Where: `BackendIdentityRepository.exchange` (`stillLive(stored)` in the `Unreachable` and non-401/403 branches) and `withAccess`.
- When a call is refused (`401` with `SessionExpired`, or with no reason), the app forces a refresh. If that refresh gets no answer, or gets `409`, `429` or `5xx`, `exchange` returns the access token the server has just refused whenever the token is still live by the phone's clock. The retried call gets `401` again, and `withAccess` applies that as a verdict: the stored session is wiped and the state shows signed out.
- A realistic chain on a flaky network: a refresh made in the 30 seconds before expiry is lost after the server rotated. The next call gets `401` with no reason. The forced refresh is lost too. The call is retried, `401` again, and the phone is signed out.
- The server keeps the session and nothing is revoked, but the person still has to sign in again.
- The rate limiter on refresh is per client address (`anonymousSubject`), so a `429` is plausible behind shared addresses.
- This is not a regression. The old code wiped on the *first* `401` with no reason. It is the same class of problem as the incident, though.
- Recommendation: in `access(force = true, used)`, if the refresh outcome is the very token `used`, return `Offline`. That is a one-line change, plus a test.

### Low

**L1. Refusals within the 60-second window are invisible.** `RefreshOutcome.Superseded` (`409`) and the lost-answer replays write no audit entry and no log line. A theft attempt refused within 60 seconds of a rotation leaves no trace. Recommendation: add an audit or log entry without tokens, as in M2.

**L2. Sessions live at deploy time start unconfirmed.** V033 adds no backfill. Until a live session's next authenticated request, its retired token is accepted again. Active phones confirm within minutes. A phone that is switched off stays open to M2 until it next makes a call. This was chosen on purpose so that phones already stuck in the lost-answer state are not revoked at deploy.

**L3. Sign-out during a refresh can leave the server session alive.** If `signOut` runs while a refresh is in flight, the app now correctly drops the late pair (`adopt` checks `current !== stored`). The old code wrote it back: see the test evidence. But `api.logout` is sent with the access token held before the rotation. If the server has already rotated, the logout gets `401`, and the server session (with its push token and latest location) stays live until the refresh token expires. The race is older than this fix. It is slightly more likely now, because a refresh keeps running after its caller is gone. Recommendation: have sign-out wait for, or join, the refresh in flight before logging out.

**L4. An unexpected exception during a refresh reaches every waiting caller.** If something unexpected throws inside `exchange` (not a network error; those become `Unreachable`), the shared result fails. Every waiting caller gets the exception, and `inFlight` is cleared. Callers already catch `Exception` (for example `PushGateway`), so nothing crashes and no session is wiped.

### Informational

**I1. Rollback was not tested.** V033 only adds a nullable column. Flyway 13.7's default `ignoreMigrationPatterns` is `*:future`, so the previous backend should start against a schema that already has V033. I did not try this: rehearse it (condition 3). The previous code never reads the column, and leaving it in place is harmless.

**I2. Logs.**
- `CallLogging` records method, path without the query string, and status only.
- The exception handler logs the request ID, path and stack trace. Request bodies are never logged, and body-decoding failures (`ContentConvertException`) are not logged at all.
- SQL receives only token hashes, never tokens.
- `RefreshRequest` is a data class whose generated `toString` would print the token. It is not logged anywhere today, but a future log line could leak it. Consider a redacting `toString`.
- The app wraps tokens in `Secret` (no printing; there is a test for this).
- **Not established:** the production Postgres logging settings (`log_statement`, `log_min_duration_statement`) are not in the repository. Even if statement parameters were logged, they would be hashes, not tokens.

**I3. Concurrency (verified).**
- `refresh` takes `SELECT … FOR UPDATE` on the session row under READ COMMITTED, which is Postgres's default; no isolation override exists in `persistence/`.
- Simultaneous refreshes run one after another. A refresh that waited for the lock finds the token retired and the new pair unused, and rotates again from the same retired token. The pair that lost the race dies.
- The test sends six refreshes at once and gets six `200`s. Exactly one pair works afterwards, the losing pairs are refused with no revocation, and the session is not revoked.
- The rotation clears `refresh_confirmed_at` in the same `UPDATE` that swaps the hashes. Confirmation (`authenticate`) is an `UPDATE … WHERE access_token_hash = ? AND refresh_confirmed_at IS NULL`. Under READ COMMITTED the `WHERE` is re-checked on the row as it stands at update time, so a request that loaded the row before a concurrent rotation cannot confirm the next pair.
- Using the old access token after a lost answer does not confirm the new pair (tested).

**I4. App structure (verified).**
- There is one `BackendIdentityRepository` (`@Singleton`, bound with `@Binds` for every interface).
- `api.refresh` has one caller, `exchange`.
- The app runs in a single process: no `android:process`.
- Every authenticated call goes through `SessionAccess.withAccess`, including the realtime socket, which gets its token with `withAccess { Ok(it.expose()) }`.
- `KeystoreRecordFile.write` writes a temp file, fsyncs it, renames it over the old one, and fsyncs the directory.

**I5. Realtime socket (outside this fix, seen while auditing).** The live-location socket keeps the access token it connected with. The server re-checks that token on every frame from the client (`LocationRoutes`). After any rotation the server closes the socket with `SessionEnded`, and `LocationCloudService` gives up until the session loop restarts it. This is lost live updates, not a sign-out. I did not check it on a phone.

**I6. The root cause is inferred, not proven.** The server logs from 4 Dec are gone. The cancelled-refresh path (`PushGateway` 3 s, `CiravaMessagingService` 8 s, `SharingRestartReceiver` 9 s), lost answers and the system killing the app all lead to the recorded audit event. The tests reproduce each of them. Which one happened on 4 Dec cannot be determined.

## The audit questions

### Server

| # | Question | Answer | Evidence |
|---|---|---|---|
| 1 | Is same-device identification cryptographically trustworthy? | **No.** It compares a client-supplied random ID that travels with the tokens. | M1 |
| 2 | Can an old refresh token be used to get credentials repeatedly? | **Yes, but only while no one has used its successor.** It never can after that. | M2, `RefreshAuditTest` (five lost answers; "never yields credentials again") |
| 3 | Is the confirmation marker updated atomically with rotation? | **Yes.** It is cleared in the same `UPDATE` as the rotation, and set only through a check on the access-token hash. | I3, `RefreshAuditTest` (old access token does not confirm) |
| 4 | Can simultaneous refreshes create several valid pairs? | **No.** The session row holds one pair, and the row lock puts the refreshes in sequence. | I3, `RefreshAuditTest` (six concurrent refreshes) |
| 5 | Does a confirmed successor permanently stop recovery with the previous token? | **Yes.** `409` within 60 s, revocation after that, and refusal once it is two generations old. It never gets credentials again. | `RefreshRetryTest`, `RefreshAuditTest` |
| 6 | Are expired, revoked and deleted sessions protected? | **Yes.** A lost-answer retry is refused for: sessions revoked by sign-out or from the device list (`SessionRevoked`); expired sessions (`SessionExpired`); locked accounts (`AccountLocked`); accounts being deleted (`SessionRevoked`). | `RefreshAuditTest` |
| 7 | Are tokens and hashes kept out of logs? | **Yes in the application.** Production Postgres logging settings are not in the repository. | I2 |

### App

| # | Question | Answer | Evidence |
|---|---|---|---|
| 1 | Does the shared refresh survive its caller being cancelled? | **Yes.** It runs in the application scope (`SupervisorJob + Dispatchers.Default`). | Tests: "caller stopped waiting"; "waiting caller still gets the new token" |
| 2 | Is only one refresh in flight at a time? | **Yes.** `inFlight` is guarded by `refreshMutex`, a new refresh starts only when none is running, and callers that arrive meanwhile share it. | Tests: "share it"; "exactly one refresh for three concurrent callers" |
| 3 | Are new tokens durably saved before use? | **Yes.** `adopt` writes the file (fsync and atomic rename) before setting `current`. | I4; tests "caller stopped waiting" (checks the store) and "a pair that cannot be stored is not used" |
| 4 | Can a storage failure discard the only usable tokens? | **No.** The new pair is not used, the old one stays in memory and on disk, and the server accepts it again. | Test "a pair that cannot be stored is not used" |
| 5 | Do process death, network loss and push timeouts recover safely? | **Yes on the server side.** The retired token is accepted until its successor is used. **App caveat:** M4. | `RefreshRetryTest`; app tests for process death, no answer and cancellation |
| 6 | Does a 401 with no reason cause needless session deletion? | **Not the first time.** It is retried through the refresh path, and the session is wiped only on a verdict from the refresh. **Caveat:** M4. | Tests: "401 naming no reason"; "token another caller has already replaced" |
| 7 | Is a 409 handled as recoverable, with no endless retry? | **Yes.** It is temporary, the session is kept, and each call makes exactly one refresh attempt. | Test "a 409 that never clears costs one refresh per call and no loop" |

## Test evidence

All counts are read from the JUnit XML, 5 Dec 2026.

**After the fixes** (the "Fixes" section above):

| Suite | Tests | Failures | Errors | Skipped |
|---|---|---|---|---|
| App unit tests (`:app:testDebugUnitTest`, 77 classes) | 641 | 0 | 0 | 0 |
| — of which `BackendIdentityRepositoryTest` | 48 | 0 | 0 | 0 |
| Backend (`:backend:test`, 51 classes, Testcontainers Postgres) | 506 | 0 | 0 | 0 |
| — of which `RefreshHardeningTest` (new) | 14 | 0 | 0 | 0 |
| — of which `DeviceKeysTest` (new) | 3 | 0 | 0 | 0 |
| — of which `RefreshAuditTest` | 9 | 0 | 0 | 0 |
| — of which `RefreshRetryTest` | 6 | 0 | 0 | 0 |
| — of which `RealtimeFlowTest` | 11 | 0 | 0 | 0 |
| — of which `MigrationsTest` (pins V034, rollback check) | 8 | 0 | 0 | 0 |

The instrumented sources compile (`:app:compileDebugAndroidTestKotlin`), including the new `KeystoreDeviceKeyStoreTest`. **It was not run:** it needs a phone, and the phones were not touched.

**The changed and new backend tests against the code before the fixes** (`30c5e8e`, temporary worktree, since removed). `RefreshAuditTest`, `RefreshRetryTest` and `RealtimeFlowTest` compile there; each fails exactly the test that encodes a fix: a two-generations-old token revokes (M3, in both refresh classes) and the socket outlives its access token (I5). Everything else passes on both versions. `RefreshHardeningTest`, `DeviceKeysTest` and the new app tests use types the old code does not have (the device key, the header names), so they cannot run against it and were not; that they fail without the fixes is reasoned from the code, not shown.

**Before the audit's fixes:**

**After the fix** (`87e408b` plus this audit's tests):

| Suite | Tests | Failures | Errors | Skipped |
|---|---|---|---|---|
| App unit tests (`:app:testDebugUnitTest`, 77 classes) | 629 | 0 | 0 | 0 |
| — of which `BackendIdentityRepositoryTest` | 36 | 0 | 0 | 0 |
| Backend (`:backend:test`, 49 classes, Testcontainers Postgres) | 487 | 0 | 0 | 0 |
| — of which `RefreshAuditTest` (new in this audit) | 9 | 0 | 0 | 0 |
| — of which `RefreshRetryTest` | 6 | 0 | 0 | 0 |
| — of which `EmailSignInFlowTest` | 12 | 0 | 0 | 0 |
| — of which `MigrationsTest` (pins V033) | 7 | 0 | 0 | 0 |

**Before the fix.** The same test files, run against the old production code at `d5aebab` in a temporary worktree (since removed):

| Class | Tests | Failures |
|---|---|---|
| `RefreshRetryTest` | 6 | 4 |
| `RefreshAuditTest` | 9 | 7 |
| `BackendIdentityRepositoryTest` | 36 | 9 |

The failures that show the original bug and the other old behaviour:

- **The incident itself.** A lost answer retried 20 minutes later gets `401`, and the session is revoked. With five lost answers spaced hours apart, the second retry already gets `401`.
- **Ended sessions.** A retry after a lost answer gets `SessionRevoked` even where the right answer is `SessionExpired` or `AccountLocked`: the old code revokes first.
- **Concurrent refreshes.** Six simultaneous refreshes gave two `200`s and four `401`s.
- **The 60-second window.** A retired token presented within 60 seconds got a new pair (`200`) even though the new pair was already in use.
- **Cancellation.** A refresh whose caller was cancelled was lost: the stored token stayed `refresh_1`. A waiting caller then caused a second refresh.
- **Storage failure.** It threw out of `withAccess`.
- **Sign-out race.** A refresh that landed after sign-out returned `Ok` and wrote its pair after sign-out (L3, first half).
- **A 401 with no reason** signed the phone out at once.

The two server tests that guard reuse detection (a retired token used after its successor revokes; a retired token from another device revokes) pass on both versions. The fix keeps them.

## What this audit could not establish

As first written; the fixes change the first and third points:

- That a refresh comes from the original phone. There is no proof-of-possession (M1). *Now there is, for sessions with a device key; see "What the fixes do not cover".*
- Production Postgres logging settings (I2).
- Rollback against a database that already has V033 (I1). *Now tested with Flyway against V034; not rehearsed on a real deploy.*
- Behaviour on a real phone (Xiaomi/HyperOS) under push wake-ups and the system killing the app. All the evidence is from unit and integration tests. The phones were not touched.
- Which path caused the 4 Dec revocation (I6).
