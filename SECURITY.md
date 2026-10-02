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
| Authentication identity (passkey, email, Google) | IMPLEMENTED — email code and passkeys end to end (ADR 0033); Google remains an optional boundary | `backend/auth`, `AuthenticationMethod.kt` |
| `Session` — description only; never the token | IMPLEMENTED | `Session.kt` |
| Trusted device list, recognition, per-device revocation | IMPLEMENTED — `GET /v1/sessions`, `DELETE /v1/sessions/{id}`, revoke-all; the account screen | `backend/sessions`, `features/auth/SessionScreen.kt` |
| Profile (display name, image) | PLANNED for Phase 3b; not created until a screen needs it | — |
| Circle membership, roles, permission boundary | IMPLEMENTED (Phase 4) — ADRs 0006, 0007 | `domain/circle`, `domain/permission` |
| Recovery methods | IMPLEMENTED — a verified email code signs into the existing account from any device; passkeys re-enrol from the account screen | `backend/auth/EmailCodeService.kt` |

## Authentication strategy

Passkeys primary, passwordless email code fallback, Sign in with Google optional
later, no passwords, no SMS as an auth method. Full reasoning in
`docs/adr/0004-authentication-strategy.md`; the implementation in ADR 0033.

**IMPLEMENTED (Phase 11c):** email code (`/v1/auth/email/start` + `verify`; one flow
for a new and a returning person; six digits, ten minutes, five attempts, one live
code per address, bound to the requesting device, stored as an HMAC under the server
pepper, never logged, enumeration-safe start response, rate-limited per client and
per address hash) and passkeys (WebAuthn relying party on webauthn4j; discoverable
credentials with user verification; challenges single-use; origin and RP id from
configuration; Digital Asset Links served from `CIRAVA_ANDROID_CERT_SHA256`). On the
LAN the Android passkey ceremony cannot succeed without an HTTPS RP id and published
asset links; the relying party is verified server-side with a real authenticator model
(`PasskeyFlowTest`) and the on-device ceremony needs the hosted HTTPS environment
(`infra/cloud/README.md`, "Passkeys on the phone") and is verified there. Without a
configured backend address the app still answers `NoBackend`.

**Hardened (Phase 17 Checkpoint B, ADR 0046).** Four corrections, each from the audit rather than from
a theory about what might be wrong:

| Correction | Why it mattered |
|---|---|
| `requireResidentKey: true` beside `residentKey: required` | webauthn4j emitted the Level-1 boolean as `false`. A client reading the old field could create a **non-discoverable** credential, which `authenticate/options` — sending `allowCredentials: []` on purpose, so the server never says which accounts exist — could then never find. It would enrol cleanly and fail at every sign-in, with every check passing |
| The challenge burn survives any input | `register` and `authenticate` consume the challenge in the same transaction that verifies the credential, and only two exception types were caught. A malformed document threw neither, escaped the lambda, **rolled the transaction back and left the challenge live for another attempt** — reopening "keep trying until the signature checks out". Both now catch `Exception` around the read and the verification; the breadth is the point, because the invariant is that the burn commits whatever the input was |
| Eleven typed failures instead of one | Every Credential Manager exception used to become `PasskeyUnavailable` → *"Passkeys aren't available on this device yet"*, so no provider, no app association, a failed screen-lock check and a server refusal were indistinguishable. `SecurityError` → `PasskeyAppNotAssociated` is the one a misconfigured relying party actually produces, and it now says the fault is Cirava's. A test asserts no two failures share a headline and that none leaks a challenge, origin, signature or credential id |
| Revocation is signalled to the credential provider | A passkey removed server-side used to stay in the provider forever, offered at every sign-in and failing each time. `signalUnknown` after a removal and `signalAllAcceptedCredentialIds` after "revoke all", both best-effort so a provider that refuses cannot make a completed revocation look like an error |

`GET /v1/auth/passkeys/configuration` reports the relying-party id, HTTPS origins, Android origin
count, package, certificate fingerprints and typed problem codes. **Unauthenticated by decision**: the
sign-in screen is where it is needed, and every field is already public — the rp id is in every options
document the server hands any caller, and the package and fingerprints are what `assetlinks.json`
exists to publish. Fingerprints are listed rather than counted because the one check only the app can
make is comparing its own signing certificate against them, which `PasskeyDiagnostics` does: it reads
this build's package and SHA-256 and reports `ThisBuildCertificateNotPublished` when a debug build
meets a server that only knows the release certificate.

**No verification was weakened to make any of this work.** RP id, origin, challenge and signature
validation are unchanged; `http://` and `localhost` are still refused outside the Local profile, and
the configuration endpoint *reports* them as faults rather than accommodating them. The on-device gate
remains blocked on an HTTPS relying-party host, which is owner-run.

## Session model

| Aspect | Status | Notes |
|---|---|---|
| Session state lifecycle (`SessionState`) | IMPLEMENTED | `Unauthenticated` `Authenticated` `Expired` reachable locally; `Revoked` `RecoveryRequired` `Locked` are server-signalled and modelled now so routing and UI are fixed |
| In-flight attempt (`AuthAttemptState`) | IMPLEMENTED | Kept separate from session lifecycle by design |
| Expiry evaluation against device clock | IMPLEMENTED | `SessionPolicy`; a wrong clock costs a re-sign-in, never a lockout; server re-validates on first use |
| Local sign-out (wipe credential + key) | IMPLEMENTED | Works offline; `signOut` never depends on a successful read |
| Access token / refresh / renewal | IMPLEMENTED | Opaque 256-bit tokens stored as SHA-256; 15-minute access, 30-day rotating refresh bound to the device id; retired-token reuse beyond a 60 s leeway revokes the session (`RefreshReuseDetected`); one refresh coordinator in the app |
| Server-side revocation, sign-out-all, session list | IMPLEMENTED | Immediate: every protected call resolves the access token against the sessions table; account screen offers per-device and everywhere-else sign-out |
| Suspicious-session handling | PARTIAL | Device mismatch and refresh reuse revoke immediately; region / impossible-travel signals would need addresses Cirava does not store — deliberately not built |
| Account lock | IMPLEMENTED (platform-set) | `accounts.state = locked` refuses new sign-ins and every session with `AccountLocked`; no automatic lock yet |
| Deletion | IMPLEMENTED | Every session revoked now, purge after a 7-day grace, cancelled by proving the email again; cascades remove everything |

## Credential storage

Android Keystore AES-256-GCM key, StrongBox where available, associated-data bound,
atomic file replace, key deleted on sign-out. **IMPLEMENTED** and verified on the
physical device. `androidx.security:security-crypto` is deprecated and not used.
Details: `docs/adr/0005-credential-storage.md`.

Known platform behaviour: some devices invalidate Keystore keys when the lock screen
is removed, and vendor keystores fail in ways the SDK does not name (`IllegalBlockSizeException`
over an invalid key blob, a bare `ProviderException`, StrongBox generation failing without
`StrongBoxUnavailableException`). Every one of them surfaces as `KeyUnavailable` from
`KeystoreRecordFile` and, for the credential store, as a clean sign-out — the correct outcome
for a device whose protection changed, and never a crash at launch. Local sign-out drops the
session state before it touches the store, so it succeeds even when the keystore does not.
Record files are fsynced before their atomic rename (and the directory after), so a power
loss cannot leave an empty, "corrupt" record behind.

## Device trust

**IMPLEMENTED (Phase 11c).** The account screen shows every signed-in device
(name the phone reports of itself, platform, method, signed-in and last-seen), marks
this one, and can sign any other out or all of them at once. Only the app-generated
`DeviceId`, the model name, the app version and first/last-seen are stored — no IP
address, user agent or hardware identifier (`AccountLifecycleTest` asserts the
columns). The list is visible to the account holder, always.

## Account recovery

**IMPLEMENTED (Phase 11c)** on the principles fixed in Phase 3:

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
| Invitation abuse | Client: expiry, single use, recipient binding, revocation (IMPLEMENTED, ADR 0008). Server: caps, rate limits, recipient blocking |

Client-side contributions: `FLAG_SECURE` on auth surfaces (**IMPLEMENTED**), no
credential in logs (**IMPLEMENTED**, tested), no persistent session without an
explicit sign-in.

## Circles, membership and the permission boundary

Full reasoning in `docs/adr/0006`, `0007`, `0008`. The one question every later
capability asks — *may this person do this, to this resource, under this
relationship, right now?* — is answered by `PermissionEvaluator`, which is pure,
deterministic and returns its reason with every decision.

| Aspect | Status | Notes |
|---|---|---|
| Circle domain, kinds, computed expiry | IMPLEMENTED | Temporary circles cannot exist without an end; expiry is recomputed on every check |
| Membership state machine (7 states, tested table) | IMPLEMENTED | Terminal states have no exits; a removed member is denied everything, including viewing |
| Roles: Owner / Admin / Member, one owner | IMPLEMENTED | Role is an input, never a bypass; no `allowEverything` branch exists |
| Permission evaluator, 11 actions, explainable decisions | IMPLEMENTED on both sides | The server runs the same `PermissionEvaluator` over database rows (`CircleAuthority`); `CircleAuthorityParityTest` proves every circle golden case decides identically (ADR 0034) |
| Consent-gated actions | `ViewLocation` IMPLEMENTED; history and safety data PLANNED | `ViewLocation` is allowed only by a `LocationShareGrant` from the target to the subject (ADR 0012); no role substitutes. History and safety data will follow the same pattern |
| Invitations: unguessable token, expiry, single use, recipient binding, revocation, self-accept refused | IMPLEMENTED | Token is a `Secret`; acceptance grants exactly `Member` |
| Invitation delivery, caps, rate limits, recipient blocking | IMPLEMENTED (delivery, rate limits); blocking PLANNED | Tokens are stored only as SHA-256, returned once at creation, redeemed under a row lock (one winner); the app shares `cirava://join/<token>` through the system share sheet; circle writes are rate-limited per account |
| Audit events for every sensitive change | IMPLEMENTED (server) | `circle_events` written in the same transaction as the change; identifiers and roles only; shown only to those the evaluator allows |
| Multi-account collaboration, cross-device state | IMPLEMENTED | The server is the authority; the phone keeps a Keystore-encrypted cache and shows whether it is current (`CircleSyncState`); offline, nothing is presented as current and every change is refused as `Unavailable` |

Abuse considerations addressed structurally: **leaving is every member's right**
(only the sole owner must transfer first); **there is no stealth membership** — every
active member can see every membership; **temporary cannot become permanent**; **a
role change or removal takes effect on the very next evaluation**.

## Location and the consent boundary

Full reasoning in `docs/adr/0009` – `0012` and, for the cloud, `0037` – `0041`. Location is
the most sensitive data Cirava will ever hold. Phase 5 established how it is collected,
described and authorised on the phone; Phase 12 made it leave the phone — only to the
server, only from a person who switched sharing on, only to viewers that person granted.

| Aspect | Status | Notes |
|---|---|---|
| Collection behind one boundary | IMPLEMENTED | `LocationDataSource` with two implementations — Play's fused client (default when Play services are usable) and the platform `LocationManager` — chosen by `LocationProviderSelector`; permission is read on every registration; `SecurityException` fails closed as `PermissionLost` (ADR 0037) |
| Manifest permissions | IMPLEMENTED | `ACCESS_COARSE_LOCATION`, `ACCESS_FINE_LOCATION`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_LOCATION`. **No `ACCESS_BACKGROUND_LOCATION`** (ADR 0040): continuous sharing is a location foreground service the person starts by a tap while the app is visible, with a persistent notification and Stop; the merged release manifest is checked |
| Permission request at the feature boundary, from a tap | IMPLEMENTED | Never during onboarding or sign-in; never repeated automatically; permanent denial routes to App Settings instead of a dialog Android will not show |
| Approximate vs precise | IMPLEMENTED | Derived from the actual grant, never inferred from an accuracy number; every sample carries its `accuracyMode` |
| Truthful timestamps | IMPLEMENTED | `capturedAt` from the monotonic clock, `receivedAt` from the injected `Clock`; future fixes rejected; wall-clock disagreement flagged as a caveat |
| Mock-location flag | IMPLEMENTED | `Location.isMock` is carried and shown as a caveat; a test provider never reads as a real fix |
| No coordinates in logs | IMPLEMENTED, tested | `Coordinate.toString()` is redacted; presentation text is asserted coordinate-free; logcat is checked on every device run |
| Consent: `LocationShareGrant`, `Action.ViewLocation` | IMPLEMENTED, server-authoritative (ADR 0038) | `location_grants` is the server's copy; on every `ViewLocation` decision the server loads the pair's latest grant into the shared evaluator's context, so a denial says why. Both people must be active members of an active circle **and** an effective grant must run from target to subject. No role path exists; the seven golden consent cases run from database rows |
| Revocation belongs to the granter | IMPLEMENTED, tested over HTTP | Recipient, admin and owner get `NotTheGranter`; revocation ends visibility on the next read and, on the stream, at once |
| "Who may see me" / "who may I see" | IMPLEMENTED from server truth | `GET /v1/location/visibility`; the location screen's sharing card lists every grant given with its expiry and a Stop, offers sharing per person per circle for 15 min / 1 h / until stopped, and "Stop sharing with everyone" |
| Publishing | IMPLEMENTED (ADR 0038, 0041) | Never starts because the app launched: needs the session, the person's switch, at least one live grant they gave and a provider; stops with any of them. Points are validated on the server (range, ±60 s future, 24 h age, accuracy/speed/bearing bounds, per-device sequence) and accepted only if newer than the row held; sign-out and session revocation delete the device's point in the same commit |
| Precision and mocked | IMPLEMENTED | The phone caps precision at what the OS granted whatever the switch says; the row keeps `mocked` and `precision`; the viewer's presentation shows both as caveats |
| A second person actually seeing a position | IMPLEMENTED, proven on hardware | `LocationCloudDeviceTest`: real provider → real backend → real WebSocket → the authorised phone's cache with freshness from capture; a member without a grant sees `NotAuthorized`; revocation drops the marker before the next point |
| Realtime | IMPLEMENTED (ADR 0039) | Token in the first frame, one connection per session, subscriptions only to circles the caller may view (refusals audited), fan-out decided by the evaluator per recipient per circle, Redis pub/sub as a bridge only, monotonic acceptance on the phone; `poll` mode on request-billed hosting |
| Continuous sharing | IMPLEMENTED (ADR 0040) | The person's own switch; foreground service with `location` type; notification with Stop that stops *sharing*; ends on sign-out, revocation, the last grant ending; never survives reboot; Play foreground-service declaration is a launch gate |
| Location history | IMPLEMENTED as storage only (ADR 0038 §7) | `location_history`, spaced 5 min, capped 400 per account, retained 1 day; the person deletes trail and point with `DELETE /v1/location/history`; no UI until Phase 21 |
| Location audit | IMPLEMENTED | `location_audit`: actor, subject, circle, action, time — grant / revoke / expire / publishing start-stop / view or subscription denied / history deleted. Never a coordinate (the table has no such column, asserted) |
| Cache on the phone | IMPLEMENTED | Latest points of visible members only, Keystore-encrypted, account-scoped (another account empties it), invalidated on `Ended`, on leaving a circle and on sign-out; a frame in flight cannot resurrect an ended member |
| Telemetry | IMPLEMENTED (in-memory, identifier-free) | Intervals and capture-to-receive latency only; never coordinates; never leaves the device; not shown to users |

Abuse considerations addressed structurally: **membership is not consent**; **an owner
cannot see a member who has not chosen to share**; **a grant cannot be revoked on
someone's behalf**; **nothing runs when the screen is not visible unless the person
turned continuous sharing on, and then a notification says so the whole time**.

### Location threat model (Phase 12)

| Threat | Mitigation |
|---|---|
| Stalking through a circle | Membership is not consent; a grant is per person, per circle, from the subject only; "who can see me" from server truth with a Stop per person; a persistent notification whenever collection outlives the screen; the sharer's audit line for every grant and revocation |
| Enumeration / scraping | No route by account id; visibility only inside a circle the caller is an active member of; per-account rate limits on publish (120/10 min), snapshot (300/10 min), grants (60/10 min); 20 subscriptions per connection, one connection per session |
| Stale authorisation | Every read and every fan-out re-evaluates from rows now; no server-side authorisation cache; a revocation reaches an open stream as a frame and blocks frames in flight |
| Stolen session | Sessions are short-lived and device-bound (ADR 0033); a revoked session's stream is closed on its next frame and its point deleted in the revocation's commit |
| Replayed / forged publication | Only the session's own account and device may publish for it; per-device sequence cursor; capture-time bounds against the server clock; monotonic replacement |
| Fake location | `mocked` is carried and shown, never rewritten; whether mocked points count for any future rule is that rule's decision |
| Cache leakage | Keystore-encrypted, account-scoped, bounded to visible members' latest points, wiped on sign-out |
| Backup leakage | `allowBackup=false` on the phone; the server's trail is small and short-lived; backups follow `infra/cloud/README.md` (encrypted, owner-held) |
| Operator access | Audit rows carry no coordinate; latest and trail are the only coordinate-bearing tables; retention is enforced by a worker, not by promise |
| Telemetry | Counters and timings only (`cirava.realtime.delivered/dropped`, request logs by path and status); coordinate-pattern grep over backend and app logs is part of every device gate |

## Maps, places and the API key

Full reasoning in `docs/adr/0013` – `0015` and `0042`.

| Aspect | Status | Notes |
|---|---|---|
| Google Maps key | EXTERNAL PROVIDER REQUIRED | Lives only in the developer's git-ignored `local.properties` as `MAPS_API_KEY`; injected into the manifest placeholder at build time; never in source, `BuildConfig`, logs or chat. Absent → "Map isn't configured on this build"; the SDK is not initialised |
| Key restrictions (to apply in Google Cloud before use) | REQUIRED | Android app restriction: package `com.cirava.app` + the SHA-1 of the signing certificate (debug now, release later — separate keys per certificate); API restriction: Maps SDK for Android, Places API (New) and Navigation SDK only (the Navigation SDK joined in Phase 14, ADR 0043); a budget alert and per-API quotas. An Android key is billable, not a server secret: restriction is what limits abuse. Setup in `infra/local/README.md` |
| One key for both SDKs | IMPLEMENTED | Maps reads the manifest itself; Places receives the manifest value through `ManifestMapConfiguration.withKey`, which hands it to one initialisation call and to nothing else. No `BuildConfig` field, no second key. DI binds the Google adapter only when the key is present |
| Map renders only Cirava's markers | IMPLEMENTED | Platform "my location" layer off; every marker comes from `MapPresenter` over the Phase 5 truth, visible places, and `Allowed` member decisions. The camera cannot reveal an unauthorized member: there is no marker to reveal |
| Member markers | IMPLEMENTED | Data is the Phase 12 cache of what the server said this person may see (`RemoteLocationRepository`); the presenter still draws only Allowed + coordinate + not stale. A circle scope keeps only the people the server listed for that circle (`MapStateAssembler`, tested). People not drawn are listed with one reason and never a coordinate; a revoked member disappears by the Phase 12 rule and is not resurrected from the cache |
| Saved places private by default | IMPLEMENTED | `PlaceScope.Private` only; `PlaceVisibility` is the single rule; circle membership exposes nothing |
| Saved places encrypted at rest | IMPLEMENTED, tested on hardware | `KeystoreRecordFile`: AES-256-GCM Keystore key, associated-data bound, atomic writes; tamper or truncation → `Corrupt`, writes refused, evidence untouched, explicit reset only |
| Screen capture on the map | IMPLEMENTED | `FLAG_SECURE`, as on auth surfaces |
| Coordinates off-device (Places) | IMPLEMENTED, bounded | Only the query text, a bias coarsened to ~1 km by the domain, one opaque session token and — on selection — a place id leave the device; responses are reduced on the spot to four fields and no provider object outlives the call (`GooglePlacesDataSource`) |
| Place search / autocomplete / details | IMPLEMENTED (Places SDK for Android (New) 5.3.0) | Four-field mask pinned by a test; one session per search; offline checked before any request; coroutine cancellation cancels the Play task; errors classified, never quoted; Google's attribution shown with results and details |
| Provider data kept | MINIMUM | A saved provider place keeps the confirmed name and kind, the coordinate, the formatted address and the provider's place id (`Place.providerRef`); nothing else, and attributions are shown, not stored |
| Location history, geofences, arrival | NOT IMPLEMENTED | The map shows the latest sample only |

## Notifications and deep links

Full reasoning in `docs/adr/0016` – `0018`.

| Aspect | Status | Notes |
|---|---|---|
| Events only from authorized operations | IMPLEMENTED | The stream carries what the circle services appended after their own authorization; the adapter re-reads memberships after the change, so a removed member is not addressed |
| Security events | IMPLEMENTED (local) | `Authenticated → Expired \| Revoked` only; suppressed while the app is in the foreground (the auth screen already says it). New sign-in / device removed REQUIRE BACKEND |
| Lock-screen content | IMPLEMENTED, tested | `VISIBILITY_PRIVATE` + a public version naming nothing; templates never contain a name, id, place, coordinate, address, token or invitation secret |
| Payload | IMPLEMENTED | Two extras: target type and id. A target is not a token |
| Tap re-authorization | IMPLEMENTED, tested on hardware | Session checked now; circle targets run `PermissionEvaluator(ViewCircle)` now; revoked access → an explicit unavailable state; signed out → the target is dropped |
| No trampolines / immutable PendingIntent / singleTop | IMPLEMENTED | Android 12+ requirements |
| `POST_NOTIFICATIONS` | IMPLEMENTED | Requested only from the settings screen or an in-app banner; never at launch or onboarding; permanent denial → Android settings; delivery checks `areNotificationsEnabled` and catches the withdrawn-permission `SecurityException` |
| Channels | IMPLEMENTED | Three, by meaning; Security is separate so it cannot be muted together with the rest |
| Security switch in preferences | NONE, by design | Security cannot be muted in-app; the OS channel remains the person's control |
| Remote push | IMPLEMENTED (ADR 0036) | A push is a wake-up (`eventId`, `targetType`, `targetId`) in an FCM data-only message; no content, no notification block, the phone fetches the fact over its session. One token per session, registered over the authenticated API, rate-limited, never logged or echoed, deleted with the session's revocation and on the platform's "unregistered". FCM spoken directly with a service account from Secret Manager; on the phone Firebase is messaging only, initialised by hand, token auto-init and delivery metrics off, no Google services plugin or JSON in the tree; the account screen says whether the phone can be woken, without a token in the text |
| Notification history | NOT IMPLEMENTED | Last 50 decisions in memory as reason codes for diagnostics; nothing persisted |

Abuse considerations addressed structurally: **a notification cannot reveal what the
tap would not be allowed to show**; **the actor never receives their own action, so
no one can make Cirava tell a target "you are being watched" through a notification**;
**a session-ended notice cannot be silenced by a circle setting**.

## Safety

Full reasoning in `docs/adr/0019` – `0022`.

| Aspect | Status | Notes |
|---|---|---|
| Who may start / ask for help | IMPLEMENTED, tested | The subject, while an active member of an active audience circle (a check-in needs a live audience) |
| Who may complete / cancel / resolve / view their own record | IMPLEMENTED, tested | The subject, **whatever became of their membership** — decided on `actor == subject` alone, before the gate (ADR 0019 amendment). `NotTheSubject` for anyone else, owner included; no role is read on any safety path |
| Who may see and acknowledge an alert | IMPLEMENTED, tested | Active members of the audience circle the subject chose; the subject cannot acknowledge their own; a removed or expired member sees nothing, re-checked on every read and every tap |
| Audience | IMPLEMENTED | A circle the subject is an active member of, chosen per session; recipients are its active members at event time. No trusted-contact list outside circles; no "everyone in every circle" |
| Location in safety data | NONE, by design | Sessions, alerts, events and notifications carry no coordinate, address or place; the alert screen links to the map, where the location-sharing grant decides (ADR 0012) |
| Notes and journey labels | IMPLEMENTED | Free text typed by the subject, ≤120 / ≤60 chars, encrypted at rest, shown only in-app to the subject (note) or the authorized audience (label); never in a notification or a log |
| Persistence | IMPLEMENTED, tested on hardware | `KeystoreSafetyRepository`: AES-256-GCM Keystore record, own alias, atomic writes, fail-closed on tampering (`Corrupt` / `KeyUnavailable` → explicit UI + reset) |
| Retention | IMPLEMENTED, tested | Open records kept; ended ones for 7 days; ≤50 records; applied on load and write. No history, no export |
| Deadlines | IMPLEMENTED (local) | Evaluated on reads, foreground and a foreground ticker; found once, however late, with the gap recorded; the Missed session and its alert land in **one write** (both or neither), and a Missed session found without an alert is repaired on the next evaluation. Not noticed while the app is closed — stated in the UI. No alarm, no service (ADR 0020) |
| Reaching other people | BACKEND REQUIRED | `SafetySyncGateway` interface, no binding; every audience delivery is `AwaitingRemoteCapability`; every surface says alerts stay on this phone. Nothing on the device simulates delivery, acknowledgement or another member |
| Emergency services | NONE, by design | Never called, never claimed. A static line tells the person to call their local number themselves |
| Urgent notifications | IMPLEMENTED, tested | Only a help request or a missed check-in reaching its audience; crosses quiet hours and the budget; still deduplicated; un-mutable in-app; own HIGH channel. Lock screen: "A safety alert needs your attention" |
| Abuse limits | IMPLEMENTED, tested | One running session per person; one open help request per person per circle; one miss per session; the audience must have agreed to be in a circle with the subject |
| Logging | IMPLEMENTED | Reason codes and identifiers only (Phase 7 `DecisionRecord`); no note, label, position or notification text is ever rendered into a log |

Abuse considerations addressed structurally: **a safety alert cannot be pointed at
someone who has not joined a circle with the subject**; **an alert cannot reveal a
position the location grant would not**; **no role can start, end or silence someone
else's check-in**; **the app never says anyone was told**.

## Driving

Full reasoning in `docs/adr/0023` – `0026`.

| Aspect | Status | Notes |
|---|---|---|
| Who starts / ends / sees their own session | IMPLEMENTED, tested | The subject only, by identity; a session has no circle, so no role can touch it |
| Who may see that someone is driving | IMPLEMENTED, tested | `ViewDriving`, consent-gated on a circle-scoped `DrivingShareGrant` from the target, effective now, both active members of an active circle. Role never read; owner/admin have no bypass; a driving grant never unlocks location and vice versa |
| What "driving" means | IMPLEMENTED, tested | Started by the person only. Evidence read from the existing location engine while the driving screen is open; the pure policy says `Unknown · NotDriving · PossibleDriving · LikelyDriving · UserStarted` with reason codes; stale, mocked, approximate or speedless samples only lower a claim; freshness is computed at read time |
| Data kept | IMPLEMENTED, tested | Per session: counts, moving seconds, a peak movement bucket, a few instants, interaction counts. **No coordinate, speed value, bearing, route or sample list** — the model has no field for them and the codec cannot carry one |
| Retention | IMPLEMENTED, tested | Active + 7 days of ended sessions, ≤20, on load and write; encrypted under its own Keystore alias, fail-closed, resettable. The evidence summary is written at most every 30 s while fixes arrive, on leaving the app, and in the same write as the end or abandonment — never a keystore write per fix |
| Phone-use awareness | IMPLEMENTED, tested on hardware | Two permission-free facts (Cirava opened; screen turned on), counted only during a session and only when the person allows; the receiver exists exactly while a session is observed **and** awareness is on (switching it off unregisters it mid-session); attach/detach happen only under the service lock, so no duplicate observer can outlive a session; never content, never a legal conclusion; always qualified "observed while Cirava was running" |
| Background / passive detection | NONE, by design | No `ACCESS_BACKGROUND_LOCATION`, no foreground service, no activity recognition, no motion sensors, no alarm; a session unobserved for 2 h is *Abandoned* on the next evaluation (ADR 0024) |
| Reaching other people | BACKEND REQUIRED | `DrivingSyncGateway` interface, no binding; every driving surface says no other phone is told |
| Notifications | IMPLEMENTED, tested | Only to the grant's audience: "Someone started/ended driving mode · In Family"; no duration, speed or place; routine priority, General channel, `drivingEnabled` switch; the subject never hears about their own session |
| Navigation, speed limits, scores, crash detection, emergency calls | NONE, by design | Stated on the screen: "Driving mode is not navigation, not a speed limit, and not a score" |
| Logging | IMPLEMENTED | Identifiers and reason codes only; no sample, speed, position or notification text in any log |

Abuse considerations addressed structurally: **nobody can be made to look like a
driver by a moving phone** (driving mode is the person's act; movement only qualifies
the read-out); **nobody sees a driving state without the driver's circle-scoped
consent**; **the record cannot become a route**.

## Navigation, trips and ETA

Full reasoning in `docs/adr/0043`.

| Aspect | Status | Notes |
|---|---|---|
| The Routes credential | EXTERNAL PROVIDER REQUIRED, backend only | `CIRAVA_ROUTES_API_KEY`, read from the environment by the backend. **Never** Android-restricted, because Google's Routes API supports IP restrictions only — an Android application restriction does not apply to it, so a routing key in an APK is an unrestricted key in every user's pocket. It is therefore never a `BuildConfig` field, a manifest placeholder, a gradle property or a response field. Absent → `RoutingNotConfigured`, and the app says so |
| The Android credential | EXTERNAL PROVIDER REQUIRED | The same Android-restricted key as ADR 0042, now also serving the Navigation SDK. Restriction to apply before use: package `com.cirava.app` + signing SHA-1; API restriction to Maps SDK for Android, Places API (New) and Navigation SDK only; budget alert and per-API quotas |
| Two credentials, never merged | IMPLEMENTED | Different homes, different scopes, different restriction models. A single key serving both would have to be unrestricted to work on the server, which is the failure this design exists to prevent |
| Who may see a trip | IMPLEMENTED, tested | `Action.ViewTrip`, consent-gated on a `TripShareGrant` from the traveller to *that circle* for *that trip*, effective now, both active members of an active circle. Role is never read; owner and admin have no bypass. A location grant never unlocks a trip and a trip grant never unlocks location — 12 golden cases pin exactly that, replayed by the backend against its own rows |
| The grant names the trip | IMPLEMENTED, tested | `Resource.TripResource(circleId, traveller, tripId)`, and the evaluator compares the grant's trip id to the resource's. A grant for one of the traveller's *other* trips is denied, so a caller that fetches the wrong grant produces a refusal rather than someone else's journey |
| What the server stores | IMPLEMENTED | A destination **label**, a state and an ETA (V006 `trips`). **No coordinate, polyline, waypoint, route geometry or trail** — the tables have no column for one and the DTO has no field for one. Route geometry never leaves the device that planned it, so a breach of these tables cannot reconstruct a journey. A response-body test fails if a field carrying geometry is ever added |
| Retention | IMPLEMENTED | A finished trip is deleted an hour after it ends, cascading to its shares. A trip is a live thing, not a record of where someone has been; there is no journey history, by design |
| Where the traveller is | UNCHANGED, separate | Position still comes only from the Phase 12 location cloud under its own grant. Sharing a trip discloses a destination and an ETA, not a position |
| Revocation | IMPLEMENTED, tested | Withdrawing a circle ends the share row, so the next read is denied by the evaluator rather than filtered by a caller; the realtime hub sends `tripEnded` so the viewer's copy disappears at once instead of freezing on a last ETA. Arrival and cancellation end every share the same way. Only the traveller may revoke — a viewer who can see the trip cannot end the sharing on the traveller's behalf |
| Failure is never reported as success | IMPLEMENTED, tested | A refused share or revocation is rolled back and said out loud (`TripSharePublisher`). Telling someone their family can follow them when nobody can is the worst outcome this feature has, so it is the case with the most tests |
| Default audience | IMPLEMENTED, tested | Empty. Chosen per trip, never inherited from the last one; a trip with no chosen circle makes no network call at all |
| Collection | IMPLEMENTED | The named demand `"trip"` on the existing Phase 12 engine, released when the trip ends or the view model is cleared. No second location service, no second listener, no second driving model, no second realtime stack |
| Cost control | IMPLEMENTED, tested | No route request on a location update: `ReroutePolicy` needs a 120 m deviation sustained 30 s, a lapsed 2-minute cooldown and an unspent per-trip budget of 8. `/v1/routes:plan` is authenticated, limited to 60 per account per 10 minutes, and served from a short Redis cache keyed by a hash of the rounded request. The provider field mask asks for four fields |
| Honesty of the ETA | IMPLEMENTED, tested | `EtaSource` (`PlannedDuration` / `LiveRoute` / `Derived`) travels with every ETA to the wire and the screen; an ETA without its source is rejected by a database CHECK. Arrival is decided by `ArrivalPolicy` with accuracy-widened radius, confirmations and hysteresis — driving past the destination does not complete a trip |
| Logging | IMPLEMENTED | Identifiers, states and reason codes only. `EncodedPolyline` prints a character count; `NavigationDestination`, `TripRow` and `SharedTrip` omit coordinates and free text from `toString`; no coordinate appears in any request log |

Abuse considerations addressed structurally: **a trip cannot be followed without the
traveller's per-journey consent**; **a grant for one journey cannot open another**;
**stopping the sharing stops it now, not at the next fetch**; **the server's copy of a
trip cannot become a route or a history**; **the routing credential cannot leak from an
APK, because it is never in one**.

## Events, the shared calendar and the family planner

Full reasoning in `docs/adr/0044`.

| Aspect | Status | Notes |
|---|---|---|
| External providers | NONE ADDED | Phase 15 introduced no provider and no credential. Google Calendar integration is deliberately not a dependency: a family's plans live in Cirava's own tables, so the feature works with no third-party account at all |
| Who may see a gathering | IMPLEMENTED, tested | `Action.ViewPlanner` / `ViewGathering` through the one `PermissionEvaluator`, on rows. An invite-only gathering a reader may not see is reported as **absent**, not forbidden — a 403 still discloses that it exists, which is the thing invite-only is for |
| Who may see an attendee arriving | IMPLEMENTED, tested | `Action.ViewGatheringArrival`, consent-gated on a `GatheringShareGrant` from that attendee, for *that circle*, for **that gathering**, effective now, both active members of an active circle. Role is never read; host, owner and admin have no bypass. `Resource.GatheringAttendeeResource` carries the gathering id and the rule compares it to the grant's, so a caller that fetches the wrong grant produces a refusal rather than somebody else's journey |
| Answering is not being followed | IMPLEMENTED, tested | `Rsvp` and the arrival grant are separate decisions with separate controls, and RSVPing "going" creates no grant. A single control that did both would be exactly the dark pattern this product exists to refuse |
| A grant expires with the occasion | IMPLEMENTED, tested | Default expiry is the gathering's end plus a 30-minute arrival grace, evaluated against the clock on every read by `GatheringGrantPolicy` — so expiry needs no sweeper and a grant that has run out stops working at the next read, not at the next cleanup job. A sweep marks rows for tidiness only |
| No grant substitutes for another | IMPLEMENTED, tested | A `LocationShareGrant`, a `DrivingShareGrant` and a `TripShareGrant` each open nothing here, and this grant opens none of them. Willingness to be seen approaching Friday's dinner is not willingness to be tracked to next month's appointment |
| Your own line is yours | IMPLEMENTED, tested | A person always sees the truth about their own journey on their own attendee line. Reading "not sharing their journey" while sharing is a small lie that teaches people the whole screen is guesswork |
| Trip ↔ gathering link | IMPLEMENTED, tested | One nullable `trips.gathering_id` (V009), set from the **traveller's own declaration**. Cirava never matches a journey to an event by coordinate proximity or by label, because a trip that happens to end near a venue is not a trip to it. The server checks the traveller is host or attendee of the gathering they named, and refuses one they cannot see the same way it refuses one that does not exist, so the call cannot be used to discover an invite-only gathering |
| The link travels one way | IMPLEMENTED | `SharedTripDto` has no gathering field. A circle that may watch a trip does not thereby learn which gathering it is for: the invitation list of an invite-only gathering and the audience of a trip are different sets of people |
| The link exists only where consent does | IMPLEMENTED, tested | `DestinationSource.Event` and the gathering id are set only when the traveller turned on "let them see you on the way". With it off the journey is an ordinary trip to a place and nothing is uploaded with which anyone could be told about it |
| Uploading a journey nobody may see | NOT DONE, deliberately | A trip with no chosen circle makes no network call, with one exception: a trip to a gathering the traveller agreed to be seen on, because reporting it is what makes that agreement mean anything. Even then **no `trip_shares` row is created** — the gathering's grant alone decides who may look |
| The destination label | IMPLEMENTED, tested | Taken from the **venue**, never the gathering's title. A destination label is the one part of a trip shown to the trip's viewers, who are not necessarily the people who were invited; "Mum's 60th" must not travel that far |
| Lateness | NOT BUILT, by design | No field, no threshold, no notification, anywhere. There is no honest version of "late" on incomplete data, and a dishonest one costs the trust the product is built on |
| Arrival honesty | IMPLEMENTED, tested | `NotSharing` (a choice), `Unavailable` (a gap) and `NotStarted` (ordinary) stay distinct, and an ETA past the shared freshness bound reads as a gap rather than being shown as a prediction. `ArrivalVisibility` takes the evaluator's answer as a parameter rather than deciding it, so there is no second opinion here to drift from the first |
| Reminders | IMPLEMENTED | Sent by the **server** on the existing five-minute maintenance pass. No `SCHEDULE_EXACT_ALARM` — a permission Google restricts to apps whose core function is alarms, which Cirava's is not — and no second scheduler. Rows are claimed with `FOR UPDATE SKIP LOCKED` behind a `reminder_sent_at` marker, so a sweep that runs twice cannot remind anybody twice. Only people who said they were coming, plus the host: telling someone who declined that the thing they declined is starting soon is how people learn to turn notifications off |
| Notification content | IMPLEMENTED | An identifier and a kind. **No gathering title, no venue, no coordinate and no announcement text** reaches a notification or a push payload |
| Realtime content | IMPLEMENTED | `RealtimeServerFrame.Planner(circleId, kind, id)` — an id and a kind on the existing Phase 12 hub. Emitted from the transactional outbox **after** the durable write commits; Redis is a transport and never a source of truth |
| Offline changes | IMPLEMENTED, tested | Kept in `KeystorePlannerOutbox`: the same AES-256-GCM, associated-data-bound, atomic, fail-closed format as the rest of the app's local state, because the queue holds the same data the planner does. Bounded oldest-out-first, collapsing by intent, and rejected **whole** on truncation, trailing bytes, an unknown version or an unknown kind — half a queue is half of somebody's intent |
| Replay safety | IMPLEMENTED, tested | Every queued operation carries the id the device generated and every server write keyed on one is idempotent, so a queue draining after a tunnel cannot produce two dinners or un-tick a task. Editing a gathering is deliberately not queueable: an edit built on a stale read is what the version check exists to refuse |
| Contacts | NOT REQUESTED | Birthdays are typed in. Reading a person's entire address book to learn four dates a year is not a trade any family should be asked to make |
| Retention | IMPLEMENTED | A cancelled gathering is dropped after its window; announcements expire; a finished trip still goes an hour after it ends, cascading to its shares. No arrival is kept as history, so no location history can be assembled from gatherings |
| Logging | IMPLEMENTED | Identifiers, states and reason codes only. Every planner type holding free text — `Gathering`, `Venue`, `Task`, `ShoppingList`, `ShoppingItem`, `Birthday`, `Announcement`, `Attendee`, `AttendeeArrival` — overrides `toString` to omit it, and `Venue` omits its coordinate |
| Reading only what a decision needs | IMPLEMENTED | The attendee list builds its authorization context from the rows the rule actually reads. It previously fetched each attendee's **location** grant as a side effect of a shared context builder — a different consent about a different question — and no longer does |
| Parity | IMPLEMENTED, tested | All thirteen new planner actions are replayed by `CircleAuthorityParityTest` against real database rows, so the app's rules and the server's cannot diverge without the build failing. The action-coverage assertion has already caught one resource shape the harness did not know named a target |

Abuse considerations addressed structurally: **being at a gathering does not let anybody watch
you approach it**; **a grant for one gathering opens no other**; **a trip cannot be attributed to
a gathering by inference**; **a trip's audience cannot learn which gathering it is for**;
**nothing in the product can generate the sentence "X is late"**; **no notification or realtime
frame carries a family's plans**; **no planner feature asks for a new permission or a new
credential**.

## Messaging

Full reasoning in `docs/adr/0027` – `0030`.

| Aspect | Status | Notes |
|---|---|---|
| Who is in a circle conversation | IMPLEMENTED, tested | Reconciled from circle membership on every read, write and circle event: active members from the moment this phone first sees them, terminal at once when their circle membership ends; the circle owner/admin get nothing more than a member |
| Who may start a direct conversation | IMPLEMENTED, tested | `StartDirectConversation` through the ordinary circle gate plus an active target: both active members of the same active circle. One conversation per pair (`DirectPairKey`), no search, no directory, nobody outside a shared circle addressable. Closes when the pair no longer share an active circle |
| Who may read / send / edit / delete / react | IMPLEMENTED, tested | `ViewConversation`, `SendMessage`, `EditOwnMessage`, `DeleteOwnMessage`, `ReactToMessage`, `LeaveConversation` on the one evaluator: an active conversation membership of the subject's own, an open conversation, and for a circle conversation an active circle membership of an active circle. Sender-only actions held to the sender. Every read re-authorized at read time, including notification taps |
| What a late joiner sees | IMPLEMENTED, tested | Join-forward: only messages inside their membership interval; older remote messages refused at the ingestion boundary; `joinedAt` never backdated; a rejoin is a new interval |
| What a removed member keeps | IMPLEMENTED, tested | Nothing: the cache, outbox and draft are deleted on the reconciliation that sees the removal (also triggered by the circle event), the screen shows "isn't available to you any more", later remote messages are refused |
| Message bodies at rest | IMPLEMENTED, tested on hardware | Encrypted per conversation under the messaging alias with per-file associated data; never in the index, never in a log, never in a notification; a conversation file cannot be swapped for the index or another conversation; nothing in `files/messaging` is readable |
| Validation | IMPLEMENTED, tested | ≤ 2 000 code points, control characters and bidi overrides/isolates dropped, blank refused; the codec refuses any stored body over 10 000 |
| Retention | IMPLEMENTED, tested | 200 per conversation, 2 000 across the store, 50 drafts, 500 labels; zero for a conversation whose membership ended; applied on load and every write |
| Owner isolation and sign-out | IMPLEMENTED, tested | Store bound to one account; a different owner wipes before use; sign-out, revocation, recovery-required and locked **wipe every messaging file and drop the key** — stricter than the Place/Safety/Driving records, which survive sign-out for the same owner; Expired only unbinds |
| Sending to anyone | BACKEND REQUIRED | `MessagingSyncGateway` unbound; every send rests at "Waiting to send"; "Sent"/"Delivered" only after a real acknowledgement; bounded manual retries with stable operation ids; no fake delivery anywhere |
| Receiving | BACKEND REQUIRED | `ingest(RemoteBatch)` exists and is tested with a deterministic fake in JVM tests only; re-authorized, deduplicated, held to the interval |
| Notifications | IMPLEMENTED, tested | "New message · In Family." / "In a private conversation.", lock screen "New Cirava message", summaries count only; never a body, sender or id; muted conversation and open-on-screen suppression; `messagingEnabled` switch (prefs v4); target re-authorized on tap |
| End-to-end encryption, media, presence, typing, display names, search | NONE, by design | E2EE needs a server for key distribution and would otherwise be invented crypto; the rest are backend or later platform decisions. Labels for people are local to the phone and never leave it |
| Logging | IMPLEMENTED | Identifiers and decision reasons only; no body, draft, label or notification text in any log (asserted over streamed logcat across three full device runs) |

Abuse considerations addressed structurally: **nobody can be messaged without an
existing circle relationship**; **nobody sees a conversation their relationship does
not cover, and nobody keeps one after it ends**; **no message can be claimed sent when
it was not**; **a hostile or corrupt store cannot make the phone allocate an unbounded
record or show another person's words**.

## Messaging synchronisation and the safety gateway

Full reasoning in `docs/adr/0045`.

**Cirava does not claim end-to-end encryption.** The transport is TLS and the server can read message
bodies, because it has to in order to store them, order them and deliver them. That is stated here and
in `MessagingContracts` rather than left to be inferred, because it is the one thing a messaging
product cannot afford to be vague about. What follows is the actual security model.

| Aspect | Status | Notes |
|---|---|---|
| External providers | NONE ADDED | Phase 16 introduced no provider and no credential. Messaging and safety ride Cirava's own API, the Phase 12 realtime hub and the Phase 11e push path |
| Who may read a conversation | IMPLEMENTED, tested | `Action.ViewConversation` through the one `PermissionEvaluator`, on rows, via `CircleAuthority.conversationContext`. A circle conversation additionally needs an active membership of a live circle; a direct conversation is decided on its own membership, because it has no circle to gate on and a dissolved circle must not close it |
| Who may edit or delete a message | IMPLEMENTED, tested | `Resource.MessageResource` carries the message **and its sender**, and the rule refuses somebody else's. Until Phase 16 the evaluator allowed `EditOwnMessage` on the conversation alone and the service checked the sender afterwards — so `NotTheSender` was a reason the rule declared and never returned. Safe with one caller on one device; unsafe the moment a server accepts the same action from anywhere. Third application of `TripResource`'s principle (0043, 0044) |
| Authorization parity | IMPLEMENTED, tested | `ConversationAuthorityParityTest` replays every conversation and message golden case against real rows. Before this phase **all of them were skipped**, honestly — there was nothing to replay against — which meant no messaging rule had ever been proven anywhere but the app. A separate class from the circle parity test because a direct conversation has no circle, so that harness cannot express one |
| Safety parity | IMPLEMENTED, tested | The safety skip was removed too, and on inspection had never been needed: a safety decision is made from the resource's subject and the reader's circle standing, both of which have always been rows. Nobody had checked that the server agrees with the app about who may see or acknowledge an alert, for want of a table nothing was reading |
| A conversation you may not see | IMPLEMENTED, tested | Reported as **absent**, not forbidden. A 403 on an id still confirms the id exists, and for a direct conversation that is a disclosure about two people. `ConversationClosed` and `NotTheSender` stay refusals: somebody who can read a conversation is entitled to know why an action was refused |
| Join-forward history | IMPLEMENTED, tested | Applied **in the query**, both for history and for catch-up: what was said before a member joined is never fetched and then filtered. A rejoin starts a new interval at the moment the circle took them back, and the circle's own interval is the authority — a bug fixed in this phase, where a removal unnoticed until somebody opened the conversation left the original boundary in place |
| Duplicate sends | IMPLEMENTED, tested | `UNIQUE (conversation_id, client_message_id)`. Idempotency is a constraint, not a convention: a retry returns the message that already exists with the sequence it already had, and two retries arriving together are settled by the index |
| Replay | IMPLEMENTED, tested | Every queued operation carries the id the device generated and every keyed server write is idempotent, so a drain that runs twice, or one racing a manual retry, cannot produce a second message |
| Message ordering | IMPLEMENTED, tested | Server-assigned per conversation under the row's own lock. `client_created_at` is recorded and never used to sort: a wrong device clock must not be able to place a message before one already delivered |
| "Delivered" | IMPLEMENTED, tested | Only from `POST /acknowledge` by a recipient's device. FCM acceptance, a published WebSocket frame and a dispatched outbox row set nothing. `DeliveryTransitions` makes it structural: `Delivered` is reachable only from `Sent`, and neither settled state goes backwards |
| Read receipts | IMPLEMENTED, tested | Opt-in, default off, and travelling as a message id rather than a sequence. An unshared position is invisible in the conversation read **and** in the change feed — two ways of asking, one answer, because "has not read it" and "is not telling you" must be indistinguishable from outside |
| Realtime content | IMPLEMENTED, tested | A kind, a sequence and an id. No body, asserted as text so a field carrying one cannot be added unnoticed. Delivered **by account** rather than by circle subscription, because a direct conversation has no circle — safe precisely because a frame is a nudge and the phone reads the conversation afterwards, where membership is checked again |
| Realtime as an optimisation | IMPLEMENTED, tested | A frame triggers a pull from the stored cursor, so there is one path by which a message enters a phone. A frame lost, duplicated or out of order cannot produce a different outcome from one that arrived cleanly |
| Push payloads | IMPLEMENTED, tested | A conversation id and an event id. No body, ever. A payload that leaked to a log, a crash report or a platform service discloses that something happened and not what. Only a **new message** wakes a phone: waking somebody for a thumbs-up is how people learn to turn notifications off |
| Outbox contents | IMPLEMENTED, tested | Ids and a sequence. An outbox row must not become a second copy of the conversation, which is also what makes it safe for one to sit in a queue |
| Offline queue | IMPLEMENTED, tested | The Phase 10 queue, encrypted with the same Keystore record format, versioned, fail-closed, bounded, ordered, idempotent on replay — and now **drained** when a session becomes usable. Deliberately not the planner's queue: that one collapses by key, and two messages are two intents |
| Enumeration | IMPLEMENTED, tested | Every read is bounded and cursor-paged; there is no call that returns a conversation whole, and a stranger with a guessed id gets 404 on every route |
| Rate limits | IMPLEMENTED, tested | Named Redis policies per family: sends 300/10 min, other writes 600, reads 600. Safety's urgent paths are deliberately more generous (120/10 min for raising and acknowledging), because somebody asking for help must never be told to wait |
| Safety authority | IMPLEMENTED, tested | Server-authoritative where synchronised. The audience is derived from circle membership **on the server** and never taken from a client: "who may be told" is exactly the decision a compromised phone would like to make for us |
| Safety content | IMPLEMENTED, tested | **No coordinate** in the migration, the contracts, the service, the routes or the gateway. A safety record is identifiers, times and states (ADR 0019); where somebody is stays the location cloud's question under its own grant. A test reads the response as text and fails on latitude, longitude, coordinate, polyline or accuracy |
| Safety delivery status | IMPLEMENTED, tested | `Sent` when the server accepted it for that person, `Delivered` when their device says it arrived, `Acknowledged` when somebody read it and said so. `AwaitingRemoteCapability` is the **absence** of a row, which says "nothing has been attempted" better than a stored word |
| Safety roles | IMPLEMENTED, tested | The audience acknowledges; the subject resolves. Neither does the other's job, and the subject cannot acknowledge their own alarm — it would be a record of nobody having looked |
| Missed check-ins | IMPLEMENTED, tested | Noticed by the **server** on the existing five-minute pass. Until Phase 16 only the subject's own device could notice, so a flat battery meant nobody was told at all — the exact circumstance a check-in exists for. The miss records when it was *observed*, not when the deadline passed |
| Safety and chat separation | IMPLEMENTED | Safety is never inserted into `messages`. A system message faked into the conversation table would acquire a conversation's semantics — editable, reactable, deletable by its "sender" — which none of them should be |
| Escalation | NOT BUILT, by design | No emergency-services field, no external contact, no automatic anything. Escalation needs its own product and legal review |
| Account deletion | IMPLEMENTED, tested | A sender's messages, memberships, reactions and acknowledgements go: somebody who asked to be forgotten asked about the part Cirava controls, and copies already on other people's phones are on those phones. A conversation is **not** deleted with its creator, and a circle is not deleted with its founder — both were cascades that would have taken a family's history away from the people still using it. `circles.created_by` was `ON DELETE RESTRICT`, which made deletion fail outright for every real user; that is fixed |
| Retention | IMPLEMENTED, tested | Messages are not dropped for age — a conversation is the history a family expects to keep. The change log is pruned after 30 days (bookkeeping, not conversation: a device behind the window reads history instead) and a conversation nobody is in is closed, then dropped 30 days later. Safety records go 72 hours after they finish |
| Logging | IMPLEMENTED, tested | Identifiers, states and reason codes. `MessageRow` prints a character count and never the words; no route logs a body. A test asserts the body is absent from the outbox, the change log, a printed row, a realtime frame and a push payload |
| Compromised device | UNCHANGED, stated | A phone whose owner is signed in can read that phone's conversations, as it always could. Encryption at rest is device-bound and fail-closed; it protects a stolen file, not a running session an attacker controls |

Abuse considerations addressed structurally: **a retry cannot become a second message**; **a device's
clock cannot reorder somebody else's words**; **nothing can claim a recipient received a message
except that recipient**; **an unshared read position cannot be obtained by asking a different way**;
**a realtime frame or a push payload cannot disclose what a permission would have refused**; **a
guessed conversation id reveals nothing, including whether it exists**; **the audience for a safety
alert is never a list a client supplied**; **a safety record cannot be used to find out where somebody
is**; and **an account that asks to be deleted now actually can be**.

**Verified on a running system, not only in a suite (2026-09-28).** The table above says "tested",
which until this gate meant Testcontainers. `infra/local/two-account-validation.mjs` then drove three
real accounts — a sender, a recipient and a stranger — through the real server, real Postgres and real
Redis over HTTP and the realtime socket: 50 checks, 0 failed. What that adds to the suite is the
confirmations that only a live system can give: a realtime frame observed on the wire with no body in
it, the sender **not** notified of its own send, a guessed conversation id answering **404 rather than
403** on both a read and a send, an unshared read position absent from the one view that could have
carried it, a message that is not `Delivered` until the recipient says so and is immediately
afterwards, and a stranger refused a circle's safety state rather than handed an empty one.

Every message body and safety note in that run carried a sentinel string, and
`infra/local/privacy-audit-messaging.sh` found it in **none** of: the backend log, its stderr, a
38,000-line device logcat, `outbox_events.payload`, `conversation_changes`, any Redis value, or an
audit table — while confirming it *did* reach `messages.body` and `safety_sessions.note`, so the
scan was not passing over an empty database. No token-shaped value, no labelled sign-in code, no
`xkeysib-`, no plaintext-code column on `email_challenges`, no coordinate column on any of the ten
messaging and safety tables, and zero `email.brevo` lines. `privacy-audit.sh` was clean in the same
state, with Redis holding only rate-limit keys — including `rl:messaging-send` and `rl:safety-urgent`,
which is the new policies being enforced rather than merely declared.

The instrumented suite passed on the Xiaomi at 144 tests, 0 failed, with all four sign-in device
tests green behind `RequireMailSink` and the backend on the in-memory sink throughout
(`email=local` in its own start line, `/v1/_local/mail` answering, zero Brevo sends). TESTING.md's
Phase 16 gate has the full record, including the eight device tests that failed first and why.

## Privacy constraints

- Never logged: tokens, codes, precise location, profile data. `Secret` enforces the
  first two; `Coordinate`'s redacted `toString` and the coordinate-free presentation
  test enforce the third (Phase 5); profile data remains a rule for later phases.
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

## Backend foundation (Phase 11b, ADR 0032)

| Control | State |
|---|---|
| PostgreSQL is the only authority; Redis holds nothing durable | IMPLEMENTED — `Db`/`RedisStore`; Redis runs without persistence locally |
| Least-privilege database roles | IMPLEMENTED — `cirava_migrator` owns the schema; `cirava_app` (the pool) has DML only: no DDL, no TRUNCATE, read-only migration ledger and `spatial_ref_sys`; proven by tests |
| Parameterised SQL only | IMPLEMENTED — `Tx.query/queryOne/execute` bind every value; no string-built SQL |
| Migrations versioned and checksummed | IMPLEMENTED — Flyway, validate on every start, `clean` disabled; a tampered checksum refuses to start (tested) |
| Secrets never in the repository | IMPLEMENTED — environment only; `application.yaml` holds non-secret defaults; the local-only password is rejected by the production profile; config `toString()` redacts |
| Production fails closed | IMPLEMENTED — `staging`/`production` refuse the dev password, plain HTTP, migrate-on-start, localhost DB |
| HTTPS only in production | IMPLEMENTED by policy and HSTS when `behindTls`; cleartext exists only for the local profile (11e terminates TLS at the platform) |
| No stack traces or internals to clients | IMPLEMENTED — one envelope; details logged with the request id only (tested on 400/404/405/413/415/500) |
| No account enumeration by error wording | DESIGNED — every code has one message; 11c routes must keep it |
| Rate limits, fail-closed for writes | IMPLEMENTED — Redis fixed window, hashed subjects, `Unavailable` when Redis is down for fail-closed policies |
| Client address trust | IMPLEMENTED — socket peer unless behind the platform proxy, then the last `X-Forwarded-For` entry only |
| Idempotent mutations | IMPLEMENTED — DB-backed keys scoped to the actor; replay / conflict / release semantics tested |
| Request ids | IMPLEMENTED — validated inbound or minted; echoed; in logs and error bodies |
| Body size ceiling | IMPLEMENTED — 256 KiB default, refused before reading |
| Security headers, no framework banner | IMPLEMENTED — nosniff, no-store, no-referrer, `Server: cirava`, HSTS behind TLS |
| Logs and traces carry no personal data | IMPLEMENTED — call log records method, path, status; traces drop query strings, client addresses/ports, user agents at export (tested); outbox payloads are ids only |
| Transactional outbox | IMPLEMENTED — ADR 0035; sinks idempotent by event id |

Not yet present, by design: authentication (11c), any personal data at rest (11c),
and every server-side authorization decision (11d, with the shared evaluator and the
golden table already asserted on the backend classpath).

## Phase 11 review (2026-09-20)

The whole Phase 11 surface — API, identity, sessions, circles, push, email,
configuration, image, Terraform, and the app's backend-facing layers — was walked
against a checklist with a file named for every control; the checklist, the four
findings and their fixes (migration password scoped to the migrate job, Netty
read/write timeouts, one HTTPS rule for every backend client, FCM dead-token
classification) are in `docs/security/phase-11-review.md`. Deferred to Phase 22: an
external penetration test and a dependency-CVE sweep.

## Backend responsibilities (summary)

Issue and refresh sessions; run the WebAuthn relying party; send and verify email
codes; maintain the session/device list with revocation; enforce every authorization
decision; write the view audit log; enforce the abuse controls above; never accept a
client's claim about who it is. For safety: carry alerts to the audience's phones and
their acknowledgements back (`SafetySyncGateway`), notice a deadline when every phone
is off, and be the only source of Sent / Delivered / Failed. For driving: carry "X is
driving" to the phones a grant allows (`DrivingSyncGateway`); any background or passive
detection is a later, separately justified platform decision.
