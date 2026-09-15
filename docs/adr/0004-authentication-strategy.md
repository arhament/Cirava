# ADR 0004 — Authentication strategy: passkeys first, email code as fallback, no passwords

**Status:** Accepted (strategy); implementation staged — see SECURITY.md for what is
implemented versus what requires a backend
**Date:** 2026-09-15

## Context

Cirava will hold the live location of families and children. Its authentication
credential is therefore also the credential a stalker or abusive partner would most
want. The choice of method is a safety decision, not a convenience one.

Options considered, with the criteria that decided them:

| Option | Why it was or wasn't chosen |
|---|---|
| Email + password | Rejected. The password most likely to be used is one reused from a breached site, which makes credential stuffing a direct route to someone's location. Also the largest recovery and support burden. |
| Passwordless email code | **Chosen as fallback and bootstrap.** No stored secret; the code is short-lived and single-use. Needed to create an account, to recover, and on devices that cannot use passkeys. Phishable, so it is not the primary. |
| Passkeys (WebAuthn via Credential Manager) | **Chosen as primary.** Phishing-resistant, no shared secret to steal or stuff, synced by the platform across a user's devices so recovery is inherent. Requires Android 9+ and a relying-party server. |
| Sign in with Google | Deferred, optional convenience only. Ties identity to a Google account and lets Google observe usage; some users reasonably refuse. Must never be the only method. |
| Sign in with Apple | Not applicable to an Android-only client. Revisit if an iOS or web client exists. |
| SMS / phone verification | Rejected as an authentication method. SIM-swap risk, SMS-pumping fraud, cost, and a phone number is a strong identifier Cirava does not need. A phone number may later be an opt-in, hashed *discovery* attribute for invitations, which is a different thing. |

## Decision

1. Passkeys are the primary credential.
2. Passwordless email code is the universal fallback and the account bootstrap.
3. Sign in with Google may be offered later as an optional convenience, never required.
4. There is no password path, and `AuthenticationMethod` has no `Password` member.
5. `minSdk` is raised from 26 to 28, the floor for passkeys. Android 8.x devices are a
   negligible share and poorly suited to the background location work coming in
   Phase 4; supporting them would mean maintaining and securing a second auth path
   for almost nobody.

## Consequences

- Every method requires a backend: a WebAuthn relying party, an email-code issuer, and
  a session service. None exists yet, so sign-in is *not functional* in this milestone
  and the client reports `AuthAttemptState.Unavailable(NoBackend)` truthfully.
- Passkeys and Sign in with Google depend on Google Play services. Devices without GMS
  fall back to email code.
- Recovery is designed around the two chosen methods: a synced passkey on another
  device, or a fresh email code followed by passkey re-enrolment. Recovery never
  proceeds from profile facts alone.
- Abuse controls that matter here — enumeration-safe responses, code rate limits,
  attempt lockouts — are server-side by definition and are documented in SECURITY.md
  as backend responsibilities rather than faked in the client.
