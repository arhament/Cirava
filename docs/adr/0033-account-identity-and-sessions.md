# ADR 0033 — Accounts, identity and sessions: verified email, passkeys, Cirava-issued sessions

**Status:** Accepted (implemented in Phase 11c)
**Date:** 2026-09-19

## Context

ADR 0004 fixed the strategy — passkeys primary, passwordless email code as bootstrap
and fallback, no passwords — and Phase 3 built the client contract that reported
`NoBackend` truthfully. 11b gave the server its foundation. 11c makes sign-in real:
an account service the app on the Xiaomi signs into over the LAN today and over
HTTPS from a hosted environment in 11e, with sessions the server can end at any
moment and a device list the person can see and act on. Every choice here is a
safety choice: this credential is the one someone who wants to follow a family
around would most like to have.

## Decision

1. **One flow for a new and a returning person.** `POST /v1/auth/email/start`
   sends a six-digit code to the address; `POST /v1/auth/email/verify` proves it. If
   no account has that address, one is created in the same transaction that issues
   the session (`accountCreated: true`); otherwise the person is signed into theirs.
   The start response is byte-for-byte the same shape whether the address is known
   or not, and rate limits apply to both, so nothing about the flow says who has an
   account. Addresses are normalised (trimmed, lower-cased) and shape-checked only.

2. **Codes are short-lived, single-use, attempt-limited, device-bound, peppered.**
   Ten minutes, five attempts, one live code per address (a new request retires the
   old), consumed on success, bound to the app-generated device id that asked for it
   (a code read over a shoulder cannot be used from another phone). Stored as an
   HMAC-SHA256 under a server pepper from the environment (`CIRAVA_AUTH_PEPPER`;
   the development value is refused in staging/production), so a copied table
   cannot be brute-forced offline. Compared in constant time. Never logged: the
   transactional email boundary (`TransactionalEmailProvider`) carries them; the
   local sink keeps messages in memory for the developer and the device tests and
   logs only the subject.

3. **Passkeys are a WebAuthn relying party on webauthn4j.** Enrolled from a
   signed-in session (`register/options` → Credential Manager `createCredential` →
   `register`), then signing in on their own as discoverable credentials with user
   verification required (`authenticate/options` → `getCredential` →
   `authenticate`). Challenges are 32 random bytes kept server-side for one use and
   five minutes; the server verifies origin, RP id hash, signature, flags and counter
   and stores only the attested public half. The user handle is the account id's 16
   bytes, never the email. The RP id is the backend's public host and the accepted
   origins are configuration (`CIRAVA_WEBAUTHN_RP_ID`, `CIRAVA_WEBAUTHN_ORIGINS`);
   the Android app's origin is `android:apk-key-hash:<sha256 of the signing cert>`,
   published through Digital Asset Links, which the backend serves at
   `/.well-known/assetlinks.json` from `CIRAVA_ANDROID_CERT_SHA256` — only when it is
   configured, so a misconfigured host answers 404 rather than a wrong statement.
   **On a LAN with a plain-HTTP backend an Android passkey ceremony cannot succeed**
   (no HTTPS RP id, no published asset links), so the app reports
   `PasskeyUnavailable` honestly and offers the email code; the relying party is
   proven server-side with a real WebAuthn authenticator model (webauthn4j-test)
   producing genuine attestation and assertion documents in the JSON shape
   Credential Manager returns, and the ceremony on the phone is verified in 11e.

4. **Sessions are Cirava-issued, opaque, and the server is the authority.** One row
   per signed-in device: a 15-minute access token and a 30-day refresh token, both
   256 random bits stored only as SHA-256. Every protected call resolves the access
   token against the table (one indexed lookup), so a revocation takes effect on the
   very next request — there is no signed token whose lifetime outlives the
   decision, and no signing key to manage or rotate. No JWTs.

5. **Refresh rotates; reuse is detected; a lost response is forgiven once.**
   `POST /v1/auth/refresh` retires the presented refresh token and issues a new pair
   (the old access token dies with it). Presenting the retired token again within
   60 seconds from the same device is treated as a retry after a lost response and
   rotates again; beyond that, or from a different device id, it is evidence of a
   copy: the whole session is revoked, the event is recorded as
   `RefreshReuseDetected`, and the legitimate holder is told `SessionRevoked` on
   their next call. The app has **one refresh coordinator** (a mutex in
   `BackendIdentityRepository.withAccess`) so concurrent callers never race two
   refreshes into that detector.

   *Amended 2026-12-05* (docs/security/2026-12-refresh-reuse-signout.md): the 60-second
   window was too short — a phone whose answer was lost retries on its next job,
   minutes or hours later, and was revoked. The test is now whether the new pair has
   been used (`sessions.refresh_confirmed_at`, V033): unused, the retired token is a
   lost-answer retry at any age and rotates again from the same retired token; used
   and within 60 seconds, it is a stale caller and gets `409` with nothing changed;
   used and later, or from another device, it revokes as before. The app's refresh
   now runs to completion even when its caller stops waiting, and is persisted before
   its token is used.

   *Amended again 2026-12-05* (docs/security/refresh-token-fix-final-audit.md, "Fixes"):
   a session is bound to an EC P-256 key the app makes in the Android Keystore for its
   device id. The public half goes with the sign-in (`X-Cirava-Device-Key`); every
   refresh of a bound session must carry a signature by it over
   `RefreshProofs.message` (`X-Cirava-Refresh-Proof`), or the session is revoked
   (`key_mismatch`). A session from an app without keys stays unbound until its first
   refresh that offers a key, which binds it. A lost-answer retry is refused past the
   retired token's own expiry and after 20 in a row (`refresh_replay_limit`). Every
   refresh token a session rotated away is remembered (`retired_refresh_tokens`, V034,
   pruned after the refresh lifetime) and revokes if it comes back. A refused stale
   refresh is in the person's history (`RefreshRefused`). The realtime socket checks
   that its session is live, not the access token it opened with.

6. **Revocation is per device, everywhere else, or by the platform.**
   `GET /v1/sessions` lists live sessions with device name, platform, method and
   last-seen; `DELETE /v1/sessions/{id}` ends one; `POST /v1/sessions/revoke-all`
   ends every other; `POST /v1/auth/logout` ends this one. A locked account
   (`accounts.state = locked`, set by the platform) refuses new sign-ins and every
   existing session with `AccountLocked`.

7. **Deletion has a grace period and is reversible by proving the email.**
   `DELETE /v1/account` signs out every device now and schedules deletion for seven
   days later; signing in again with a verified code or a passkey in that window
   cancels it (`DeletionCancelled`) — nothing was removed yet. A maintenance pass
   deletes due accounts; cascades take devices, sessions, passkeys, challenges and
   audit with them, and `AccountDeleted` goes on the outbox. The address is free
   again afterwards, as a brand-new account.
   *Superseded in part by ADR 0051 (2026-10-30):* no `AccountDeleted` event is written, and events
   naming the account are removed at purge — nothing consumed the event, and it was itself a lasting
   copy of the deleted account's id.

8. **Personal data at rest is exactly what the product needs.** The verified email,
   device names (what the phone reports of itself, ≤ 64 chars), passkey public keys
   and the person's own audit trail. No IP addresses, user agents, phone numbers or
   locations are stored anywhere in the identity tables (a test asserts the columns);
   rate-limit subjects are hashed; call logs record path and status only. The audit
   trail (`GET /v1/account/audit`) shows the account holder their own history —
   signed in / out, sessions revoked, passkeys added / removed, deletion requested /
   cancelled, reuse detected — with device name and method, and nobody else's.

9. **The client owns storage and honesty.** The session is stored under the
   Keystore (ADR 0005) as codec v2: session id, refresh token, access token and its
   expiry; instants at whole seconds so what is in memory equals what a restart reads.
   Verdicts map to `SessionState`: `SessionRevoked` → Revoked, `SessionExpired` →
   Expired, `AccountLocked` → Locked, `AccountPendingDeletion` → RecoveryRequired;
   the auth screen explains each. A network failure is never a verdict: the session
   stays and the operation reports `Offline`. Without a configured backend
   (`CIRAVA_BACKEND_BASE_URL` empty) every attempt still answers `NoBackend`. A
   release build refuses a non-HTTPS backend address; cleartext exists only in the
   debug network-security config for the LAN.

10. **Optional Google sign-in stays a boundary.** `AuthenticationMethod.Google` and
    the session column accept it; no route, table or client code implements it. It
    needs OAuth client ids the developer must provision, and it is never required
    (ADR 0004).

## Alternatives considered

- **JWT access tokens** — rejected: a signed token outlives a revocation for its
  whole lifetime unless a denylist is consulted anyway, and adds key management.
  At this scale one indexed lookup per request is cheaper and immediate.
- **Refresh tokens without rotation** — rejected: a copied token would be
  indistinguishable from the legitimate one forever.
- **Strict rotation with no leeway** — rejected: a lost response on a flaky mobile
  network would sign the person out for no fault of theirs.
- **Storing codes as plain SHA-256** — rejected: six digits fall to a dictionary in
  milliseconds without the pepper.
- **A fake passkey path for the LAN** — rejected: the product never pretends;
  `PasskeyUnavailable` is the truth until asset links exist.

## Consequences

- SECURITY.md's identity, authentication, session, device-trust, recovery and
  deletion rows flip to IMPLEMENTED with their evidence.
- The Android device suite gains `BackendIdentityDeviceTest`, which signs in to the
  developer's backend over the LAN with a real code, stores the session under the
  Keystore, lists devices, signs out, deletes and revives; it is skipped, and says so,
  when no backend address is configured on the build.
- 11d attaches the actor to circle routes through the same `authenticated { }`
  wrapper and keys rate limits by account id.
- 11e provides a real transactional email provider (`CIRAVA_EMAIL_PROVIDER`), the
  HTTPS host as RP id, the signing-certificate fingerprints for asset links, and
  verifies the passkey ceremony on the Xiaomi.
