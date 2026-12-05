# A single install signed out as "refresh reuse" (4 Dec 2026)

## What happened

At 13:49:47 UTC on 4 Dec 2026 the production server revoked the owner's Xiaomi session
(created 24 Nov) with `revoked_reason = refresh_reuse` and audit event
`RefreshReuseDetected`. Revocation deletes the session's push token and its published
location in the same commit, so the phone was signed out and location sharing stopped
without anything on screen until the owner signed in again. The server's log lines from
that moment are gone (the backend container was recreated on 5 Dec), so the exact
trigger can't be read back. What follows is from the code at `585dae7`, which is what
was deployed, plus tests that reproduce it.

## How one honest install presents a used refresh token

The server rotated on every refresh and kept one retired token. If the retired token
came back from the same device within **60 seconds**, the server rotated again. If it
came back later, the server revoked the session.

The 60 seconds assumed the phone retries straight away. Several normal paths make the
phone send the token, have the server rotate and commit, and then never store the
answer:

1. **The caller stops waiting (most likely on 4 Dec).** `PushGateway.deliver` gives the
   circle refresh `CIRCLE_REFRESH_MILLIS = 3000` ms. `CiravaMessagingService` gives the
   whole wake-up 8 s, and `SharingRestartReceiver` gives restart recovery 9 s. A push
   that wakes a cold process finds an access token older than 15 minutes, so the first
   authenticated call refreshes. On a waking network that takes longer than 3 s (the
   comment in `PushGateway` records exactly this, measured on the phone). The timeout
   cancelled the coroutine inside `api.refresh`. The request had already reached the
   server, which rotated. The app never wrote the answer, and memory and disk still held
   the old token. The process then went back to sleep. The next job (a push, the location
   loop, a WorkManager run) came minutes later, presented the old token, and the session
   was revoked. The refresh mutex didn't help: it serialises refreshes but runs each one
   inside its caller's coroutine, so cancelling the caller abandoned the refresh.
2. **The answer is lost.** The request times out (20 s), the network drops, or the body
   can't be read. All of these come back as `ApiResult.Unreachable`. The app keeps the
   old token, and if its next try is more than 60 s later it is revoked.
3. **The process is killed between the server's commit and the store write.** HyperOS
   kills background apps aggressively. The result is the same as 2.
4. **The 60 s retry itself.** It shifted the pair from the lost answer into "retired" and
   forgot the original token. A second lost answer left the phone holding a token the
   server no longer knew at all, so the phone was signed out.

Two app paths also signed the phone out locally with no server revocation:

5. **A refresh that gets no answer still spent a dead access token.** The call went out
   with an already-expired token. Its 401 then led to a second refresh and, depending on
   the answer, to a local verdict.
6. **A 401 that names no reason was treated as a sign-out.** That is what the server
   says for an access token it no longer knows, which is exactly the token a concurrent
   refresh just replaced. A call in flight across a refresh wiped the session on the
   phone.

There is no second process (`android:process` is not used) and no second refresh path
(`api.refresh` has one caller), so two refreshes racing inside one process was not the
cause.

## The fix

**Server (protects phones running the app that is already installed):**

- New column `sessions.refresh_confirmed_at` (migration `V033`). A rotation sets it to
  NULL. The first request authenticated with the new access token sets it, keyed on
  that token's hash so a request racing the rotation can't confirm the next pair.
- When a retired refresh token comes back from the same device:
  - **new pair never used**: the answer was lost, and the retired token is still the
    only credential anyone has shown. Rotate again at any age, and keep the same token
    as the retired one, so a retry whose answer is also lost can be retried again.
  - **new pair used, within 60 s**: a stale caller. Answer `409 Conflict` without
    rotating and without revoking. The deployed app treats non-401/403 refresh answers
    as transient.
  - **new pair used, after 60 s, or from another device**: a copy exists. Revoke and
    record `RefreshReuseDetected`, as before.
- Real reuse detection is kept where it means something. Once the holder has used the
  new pair, any later appearance of the old token revokes the session. If a thief uses a
  stolen token first, the victim's next refresh presents a retired token whose successor
  has been used, and the session is revoked. The one weakened case: a thief who replays
  the old token while the victim has not yet used a freshly rotated pair. The app uses
  the new pair within seconds of a refresh, because a refresh only happens on the way to
  a call. That thief also gains nothing the victim's next refresh doesn't take away.
  Without the column the server cannot tell a lost answer from a theft, and lost answers
  are routine on phones.

**App (`BackendIdentityRepository`):**

- **Single-flight refresh that outlives its caller.** The exchange runs in the
  application scope. Callers that arrive while it is in flight await the same result. A
  caller that stops waiting (push budget, worker stop, screen left) no longer abandons it.
- **Persisted before use.** The new pair is used only after the store has written it.
  If the write fails, the old token stays, and the server's lost-answer rule lets the
  phone retry with it.
- **No dead token on the wire.** If the refresh gets no answer and the stored access
  token has already expired, the call reports `Offline` instead of sending it.
- **A 401 with no reason, or `SessionExpired`, goes through the coordinator.** If another
  caller has already replaced the token, the call is retried with the new one and no
  refresh is made. Otherwise one refresh is made, and its refusal (if any) is the verdict.
- A `409` on refresh is transient: the session is kept.
- A refresh that finishes after a sign-out, a verdict or a new sign-in is discarded, so a
  late answer can't bring back a session the person ended.

## Tests

Results from 5 Dec 2026 (read from the JUnit XML):

- Red, before the fix: the new backend test run on `d5aebab` failed 4 of 6, and the app
  test class failed 5 of 31. The failures were exactly the ones listed below.
- Green, after the fix: the app unit suite passed 624 of 624 (77 classes). The backend
  suite passed 478 tests, except for `MigrationsTest`, which pins the migration list.
  With `033` added to that list it passed 7 of 7.

- `backend/src/test/kotlin/com/cirava/backend/auth/RefreshRetryTest.kt`. Against the
  deployed code, three of its tests fail: a lost answer retried after 20 minutes (`401`,
  the session revoked, which is the production symptom), two lost answers in a row, and
  a retired token whose successor is unused after a second rotation. The stale-caller
  test also fails (it gets `200` and a new pair instead of `409`). The reuse and
  other-device tests pass before and after.
- `EmailSignInFlowTest` "refresh rotates the pair and a retired token is detected" is
  updated to the new rule: within the leeway after the pair is used the answer is now
  `409`, not a new pair.
- `app/src/test/java/com/cirava/app/data/identity/BackendIdentityRepositoryTest.kt`.
  Against the old repository, these fail: a refresh whose caller stopped waiting (it
  sent the old token again), no dead token after an unanswered refresh, a 401 with no
  reason (it signed out), a 401 for a token another caller replaced (it signed out), and
  a 409 on refresh.

## Follow-up

The final audit of this fix ([refresh-token-fix-final-audit.md](refresh-token-fix-final-audit.md))
found four medium and four low issues. All are fixed on this branch; see that document's
"Fixes" section. The largest change is that a session is now bound to a Keystore key and
every refresh must be signed by it, so the "same device" checks above are a proof and no
longer just a matching string.

## Not done here

- Nothing is deployed. The server change needs `V033` and a backend deploy, which needs
  the owner's approval. Until then the deployed server keeps the 60-second rule, and the
  installed app keeps abandoning cancelled refreshes.
- The owner's Xiaomi stays signed out until the owner signs in on it.
- The push and boot budgets (3 s, 8 s, 9 s) are unchanged. With the refresh detached from
  its caller they no longer lose a rotation. They can still end a wake-up before the
  refresh finishes, and the refresh then lands on the next wake-up.
