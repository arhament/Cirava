# Cirava — Security

Identity is the boundary beneath everything Cirava will do: circles, permissions,
location, safety, messaging, gatherings, AI authorization. This document is the source
of truth for how that boundary is designed.

Every item is tagged:

- **IMPLEMENTED** — exists in this repository and is tested.
- **PLANNED** — designed here; implementable client-side without a server.
- **REQUIRES BACKEND** — cannot exist until an identity service exists. Not simulated.

## Principles

1. The Android client is never the final authority on authorization. Every sensitive
   operation is re-checked by the server. Client state is a *view* of authorization.
2. No passwords. See ADR 0004.
3. Secrets are typed. Credential material is only ever held in `Secret`, which renders
   as `Secret(***)` through every printing channel. **IMPLEMENTED** and tested.
4. Fail closed. A session that cannot be verified is not a session. **IMPLEMENTED**.
5. No secret is stored in ordinary `SharedPreferences`, logged, or placed in source
   control. Backend secrets never ship in the client.
6. Collect only what has a security purpose.

## Identity model

Concepts are kept separate; there is no single "User" object.

| Concept | Status | Where |
|---|---|---|
| `AccountId` — opaque, server-issued | IMPLEMENTED | `domain/identity/Identifiers.kt` |
| `DeviceId` — app-generated, rotated on sign-out; not a hardware identifier | IMPLEMENTED (type) | same |
| Authentication identity (passkey, email, Google) | IMPLEMENTED as `AuthenticationMethod`; enrolment REQUIRES BACKEND | `AuthenticationMethod.kt` |
| `Session` — description only; never the token | IMPLEMENTED | `Session.kt` |
| Trusted device list, recognition, per-device revocation | REQUIRES BACKEND | — |
| Profile (display name, image) | PLANNED for Phase 3b; not created until a screen needs it | — |
| Circle membership, authorization | Phase 3 (Circles) and later | — |
| Recovery methods | REQUIRES BACKEND | — |

## Authentication strategy

Passkeys primary, passwordless email code fallback, Sign in with Google optional
later, no passwords, no SMS as an auth method. Full reasoning in
`docs/adr/0004-authentication-strategy.md`. **All methods REQUIRE BACKEND.**

The client contract exists now (**IMPLEMENTED**): `IdentityRepository.beginSignIn`
returns `AuthAttemptState.Unavailable(NoBackend)` and the auth screen says so in plain
language. The tap → attempt → state → message path is the one a working sign-in will
use; only the repository's answer changes.

## Session model

| Aspect | Status | Notes |
|---|---|---|
| Session state lifecycle (`SessionState`) | IMPLEMENTED | `Unauthenticated` `Authenticated` `Expired` reachable locally; `Revoked` `RecoveryRequired` `Locked` are server-signalled and modelled now so routing and UI are fixed |
| In-flight attempt (`AuthAttemptState`) | IMPLEMENTED | Kept separate from session lifecycle by design |
| Expiry evaluation against device clock | IMPLEMENTED | `SessionPolicy`; a wrong clock costs a re-sign-in, never a lockout; server re-validates on first use |
| Local sign-out (wipe credential + key) | IMPLEMENTED | Works offline; `signOut` never depends on a successful read |
| Access token / refresh / renewal | REQUIRES BACKEND | Refresh tokens rotate on use; access tokens short-lived |
| Server-side revocation, sign-out-all, session list | REQUIRES BACKEND | |
| Suspicious-session handling | REQUIRES BACKEND | New device, new region, impossible travel → require re-auth |

## Credential storage

Android Keystore AES-256-GCM key, StrongBox where available, associated-data bound,
atomic file replace, key deleted on sign-out. **IMPLEMENTED** and verified on the
physical device. `androidx.security:security-crypto` is deprecated and not used.
Details: `docs/adr/0005-credential-storage.md`.

Known platform behaviour: some devices invalidate Keystore keys when the lock screen
is removed. That surfaces as `CredentialStoreException.KeyUnavailable` and results in a
clean sign-out, which is the correct outcome for a device whose protection changed.

## Device trust

**PLANNED / REQUIRES BACKEND.** A user will be able to see every signed-in device,
recognise it (model, first seen, last seen), revoke it, and revoke all. Only
`DeviceId`, device model, and first/last-seen timestamps are collected — nothing that
could function as a tracking identifier. Device trust must never become covert
tracking; the list is visible to the account holder, always.

## Account recovery

**REQUIRES BACKEND.** Principles fixed now:

- Recovery proceeds only from a verified email code, followed by passkey re-enrolment.
- Recovery never proceeds from profile facts (name, birthday, circle members).
- Lost phone: sign in on the new device with a synced passkey or an email code; old
  device revoked from the session list.
- Compromised device: sign-out-all from any other device; the compromised device's
  refresh token is invalid on next use.
- Unavailable email: this is the one hard case; recovery contacts (a trusted circle
  member vouching) are a Phase 11 privacy-feature candidate, not a shortcut to build now.

## Authorization boundary

```
Android client            (holds a session; renders what the server allows)
        ↓ bearer credential over TLS
Authentication API        (issues and refreshes sessions; REQUIRES BACKEND)
        ↓
Identity service          (accounts, methods, devices, recovery; REQUIRES BACKEND)
        ↓
Authorization             (every location/circle read is checked here, never trusted
                           from the client; REQUIRES BACKEND)
```

The client never decides whether it may read another person's location. It asks, and
the server answers — and records the read for the view audit log (ADR 0003).

## Abuse resistance — what belongs server-side

Documented so it is not forgotten, and not faked in the client:

| Threat | Server responsibility |
|---|---|
| Account enumeration | Identical responses and timing for known and unknown emails on "send code" |
| Code brute force | Short TTL, single use, attempt limit per code, lockout with backoff |
| Credential stuffing | Not applicable — no passwords |
| Automated registration | Rate limits per IP/device, proof-of-work or attestation if abused |
| Session theft | Short access tokens, rotating refresh tokens, revocation list, device binding |
| Recovery abuse | Recovery only via verified email + re-enrolment; alert all devices on recovery |
| Invitation abuse | Phase 3 (Circles): invite caps, expiry, revocation |

Client-side contributions: `FLAG_SECURE` on auth surfaces (**IMPLEMENTED**), no
credential in logs (**IMPLEMENTED**, tested), no persistent session without an
explicit sign-in.

## Privacy constraints

- Never logged: tokens, codes, precise location, profile data. `Secret` enforces the
  first; the others are rules for later phases.
- No analytics around authentication events. If diagnostics are ever added, they carry
  no identifiers.
- No advertising identifiers anywhere in identity.
- Onboarding requests no permissions and collects nothing.

## Threat considerations not yet mitigated

Recorded honestly:

- Root/compromised OS: Keystore protects the key, not a process that can read memory
  after decryption. Out of scope for a client; mitigated server-side by short token
  lifetimes and revocation.
- Overlay/tapjacking on auth screens: `FLAG_SECURE` blocks capture; touch filtering
  is not yet applied. Revisit with the first real sign-in screen in 3b.
- Clipboard: an email code pasted from the clipboard is readable by other apps on
  older Android. Prefer autofill from the notification/email client in 3b.

## Backend responsibilities (summary)

Issue and refresh sessions; run the WebAuthn relying party; send and verify email
codes; maintain the session/device list with revocation; enforce every authorization
decision; write the view audit log; enforce the abuse controls above; never accept a
client's claim about who it is.
