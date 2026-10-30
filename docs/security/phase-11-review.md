# Phase 11 security review

**Scope:** everything Phase 11 added — the `/v1` API and its plugin graph, identity and
sessions, circles and invitations, push, email, configuration and secrets, the container
image and the Terraform environment, and the app's backend-facing layers (transport,
credential store, deep links, push). **Method:** a checklist walked against the code
(each row names the file that proves it), the existing test evidence, and a fix for
every finding that had one. Reviewed 2026-09-20 at `cfb4f3c` + this change.
**Not done:** an external penetration test and a dependency-CVE sweep with a live
database; both are Phase 22 items and are listed at the end.

## Findings and what changed

| # | Severity | Finding | Fix |
|---|---|---|---|
| 1 | Low | The serving container received the migration role's password (`CIRAVA_DB_MIGRATION_PASSWORD`) although a hosted profile never migrates at start. A compromise of the running service would have handed over the schema owner's credential. | `infra/cloud/terraform/main.tf`: the secret is mounted into the migrate job only; the service's environment no longer names it (`BackendConfig` defaults the migration password to the application password when absent, which it never uses). |
| 2 | Low | Netty accepted requests with no read or write timeout, so a client that trickles a body or never reads its response could hold a worker indefinitely. The hosted proxy caps a request at 30 s; the local backend had no cap. | `application.yaml`: `requestReadTimeoutSeconds: 30`, `responseWriteTimeoutSeconds: 30`. |
| 3 | Low | Only the identity client asserted "release builds talk HTTPS only" at construction; the circle and push clients did not. The release network-security config already forbids cleartext, so the failure would have surfaced at the first request rather than at start — later and less clearly. | `di/IdentityModule.kt`: one `BackendAddress.configured()` that every module uses. |
| 4 | Info | `FcmPushSender` treated every 400/403 as a dead token — a permissions mistake on our side would have deleted every address we hold. Found and fixed during 11e before commit; recorded here because it is the kind of mistake this review looks for. | Only `UNREGISTERED`, `SENDER_ID_MISMATCH`, or an `INVALID_ARGUMENT` whose field violation names `message.token` forgets a token; anything else is retried and then dead-lettered for a person. `FcmPushSenderTest`. |

## Checklist (backend)

| Control | State | Where |
|---|---|---|
| Sessions: opaque 256-bit tokens from `SecureRandom`, stored as SHA-256, 15-min access / 30-day rotating refresh, device-bound, reuse of a rotated refresh token revokes the session and is audited, device mismatch revokes | IMPLEMENTED, tested | `sessions/Sessions.kt`, `infrastructure/Tokens.kt`, `EmailSignInFlowTest`, `AccountLifecycleTest` |
| Email codes: six digits from `SecureRandom`, HMAC-SHA256 under a pepper from the environment, bound to the requesting device, five attempts, ten minutes, single use, compared in constant time under `SELECT … FOR UPDATE` | IMPLEMENTED, tested | `auth/EmailCodeService.kt` |
| Enumeration: `email/start` answers 202 whether or not the address exists; `accountCreated` is only revealed after the code is verified | IMPLEMENTED | `api/AuthRoutes.kt` |
| Passkeys: webauthn4j relying party, origin list from configuration, challenges single-use and expiring, user verification required | IMPLEMENTED, tested with a real authenticator model | `auth/PasskeyService.kt`, `PasskeyFlowTest` |
| Rate limits: per client address and per address on sign-in, per account on writes, refresh, push; counters in Redis under real TTLs, subjects hashed, **fail closed** on a Redis fault | IMPLEMENTED, tested | `api/RequestGuards.kt` |
| Client address: the socket peer unless `behindTls`, in which case the **last** `X-Forwarded-For` entry (what the platform appends); never trusted otherwise | IMPLEMENTED, tested | `RequestGuards.clientAddress` |
| Idempotency: `(scope, key)` where the scope is the actor; a replay with a different body is refused; keys expire | IMPLEMENTED, tested | `api/Idempotency.kt` |
| Input: strict JSON (`ignoreUnknownKeys=false`), body limit 256 KB, every path id parsed as a UUID, every string bounded at the service boundary and by a `CHECK` in the schema | IMPLEMENTED, tested | `Application.kt`, migrations |
| SQL: every statement parameterised; no string-built SQL exists (`grep` for concatenated `SELECT/INSERT/UPDATE/DELETE` finds none) | VERIFIED | `persistence/`, every `*Store` |
| Errors: one envelope, request id, stable codes; a 500 says "Something went wrong on our side." and the cause goes to the log with the request id only | IMPLEMENTED, tested | `api/ApiErrors.kt`, `ApiContractTest` |
| Headers: `X-Content-Type-Options: nosniff`, `Cache-Control: no-store`, `Referrer-Policy: no-referrer`, `Server: cirava`, HSTS when behind TLS; no CORS (no browser client) | IMPLEMENTED, tested | `Application.kt` |
| Logs: method, path, status, request id; never a query string, body, address, token, code or email; the local email sink logs the subject only; push logs event ids and counts | VERIFIED by grep and by the device runs' backend log | `Application.kt`, `notifications/`, `push/` |
| Secrets: environment or mounted file only; `toString` redacts; production refuses every development default and any `local` provider | IMPLEMENTED, tested | `infrastructure/BackendConfig.kt`, `BackendConfigTest` |
| Local-only routes (`/v1/_local/mail`, `/v1/_local/push`) exist only in the `Local` profile | IMPLEMENTED | `AuthRoutes.kt`, `PushRoutes.kt` |
| Push: one token per session, unique per token, bounded, never echoed or logged, deleted with the session's revocation and with the account, forgotten on the platform's "unregistered"; wake-ups carry identifiers only; fan-out only to accounts with a standing in the circle or named by the event | IMPLEMENTED, tested | `push/`, V004, `PushFlowTest` |
| FCM credentials: service-account JSON from the environment, parsed once, key never logged; RS256 assertion scoped to messaging; bearer cached | IMPLEMENTED, tested | `push/FcmPushSender.kt` |
| Least privilege in the database: the application role owns nothing and cannot change the schema (tested); migrations run as the owner role in a deliberate step (`backend migrate`) | IMPLEMENTED, tested | `MigrationsTest`, `infra/cloud/scripts/grant-app-role.sql` |
| Container: JRE-only image, non-root user, no secret or address baked in; `.dockerignore` keeps `local.properties` and build output out of the context | IMPLEMENTED | `infra/cloud/Dockerfile`, `.dockerignore` |
| Hosted environment: secrets only in Secret Manager, the service account holds only `secretmanager.secretAccessor`, the migration password reaches the job only (finding 1), Redis over TLS, Postgres with `sslmode=require`, request timeout 30 s, at most two instances, a budget alert before the first dollar | IMPLEMENTED (validated, not applied) | `infra/cloud/terraform/main.tf` |
| Slow clients | FIXED (finding 2) | `application.yaml` |
| Reads are not rate-limited per account | ACCEPTED — authenticated only; Cloud Run's `max_instance_count = 2` and the budget bound the cost; revisit with Phase 12 traffic | — |

## Checklist (app)

| Control | State | Where |
|---|---|---|
| Transport: HTTPS only in release (network security config, system trust anchors); cleartext only in the debug source set; every backend client refuses a non-https address in release at construction (finding 3) | IMPLEMENTED | `res/xml/network_security_config.xml`, `di/IdentityModule.kt` |
| Credentials: session under the Keystore, fail-closed, wiped on sign-out and on any revocation verdict; refresh serialised behind one mutex | IMPLEMENTED, tested | `data/identity/` |
| Components (merged release manifest): `MainActivity` is the only component exported without a permission (launcher and the `cirava://join` link); the messaging service is not exported; the three library components that are exported — Firebase's `FirebaseInstanceIdReceiver`, Play's `RevocationBoundService`, androidx's `ProfileInstallReceiver` — each require a system-held permission (`c2dm.permission.SEND`, `REVOCATION_NOTIFICATION`, `DUMP`); Compose's `PreviewActivity` and the test `ComponentActivity` exist in the debug manifest only | VERIFIED against `build/intermediates/merged_manifest/release` | `AndroidManifest.xml` |
| Deep link: the token is parsed, bounded and never logged; joining goes through the authenticated API which decides | IMPLEMENTED, tested | `domain/circle/InvitationLink.kt`, `JoinCircleScreen` |
| Push: only a well-formed identifiers-only payload is acted on; the fetch is authenticated; the account screen line never shows a token; Firebase token auto-init and delivery metrics off; API key restricted in the console (documented) | IMPLEMENTED, tested | `data/push/`, manifest, `infra/cloud/README.md` |
| Backups: `allowBackup=false`, so no session or cache leaves the device through Android backup | VERIFIED | manifest |
| Logging: no `Log.*` in `data/` mentions a token, code or secret | VERIFIED by grep | — |

## Deferred, and to whom

- **Penetration test** of the hosted environment — Phase 22, once it exists.
- **Dependency CVE sweep** — Phase 22 with a tool that has a database; versions are pinned and were verified against Maven Central on 2026-09-18/19.
- **Base-image digest pinning** in the Dockerfile — when the first image is built, pin the digests that build.
- **Per-account read rate limits** — with Phase 12's realtime traffic, where the numbers exist.

---

# Phase 12 addendum — location cloud review (2026-09-20)

**Scope:** V005 and the `location/` package, `/v1/location/*`, `/v1/circles/{id}/locations`,
`/v1/circles/{id}/location-grants`, `/v1/location-grants/{id}`, `/v1/realtime`, the app's
`data/location/cloud` package, the foreground service, and the Terraform change. The threat
model is in SECURITY.md ("Location threat model"). Findings during the phase, all fixed
before commit:

| # | Severity | Finding | Fix |
|---|---|---|---|
| 1 | Medium | A `Location` frame already in flight when a `visibility: Ended` frame landed would have re-created the revoked member's marker on the phone until the next snapshot. | `RemoteLocationRepository.applyEvent` ignores a member whose visibility ended until a snapshot re-includes them; tested. |
| 2 | Medium | The server's authorisation context loaded only *live* grants, so a revoked grant was reported as "no grant" — a denial with the wrong reason (and a parity failure against the golden table). | `findLatestGrant`: the pair's most recent grant whatever its state; the evaluator's `GrantPolicy` decides; parity from rows passes for all seven consent cases. |
| 3 | Low | A signed-out device's last point stayed visible to viewers until it expired or the person stopped by hand. | Session revocation deletes the device's `latest_locations` row in the same commit (`Sessions.revokeInTx`); tested over HTTP. |
| 4 | Low | The realtime writer was cancelled before the `Closing` frame flushed, so a client saw a bare close instead of its reason. | The route drains the writer before closing the socket; tested. |
| 5 | Info | The device suite's sign-in count (12 per run) exceeds the per-client sign-in limit (10 per 10 min), which is a *good* limit. | The limit became configuration with the production default unchanged and **refused above 10 in hosted profiles**; the LAN developer backend runs 40. |
| 6 | Info | Observed, not found: a harness bug made 32 clients publish every 250 ms; each was cut off with 429 after its 120 points, the other operations were unaffected (146 reads, 0 failed) and every accepted point still fanned out. | Nothing to fix — the publish limit holds under a runaway client. Kept here as the one measurement of it. |

Checklist walked (each row verified in code or by a test named in TESTING.md): no route by
account id; every location read inside a circle the caller is an active member of, decided
per member by the shared evaluator over rows; publish only by the session's own account and
device with a per-device sequence, capture-time bounds against the server clock, coordinate
and accuracy/speed/bearing bounds, monotonic replacement; rate limits on publish, read,
grants; realtime token in the first frame, one connection per session, subscriptions
validated and refusals audited, fan-out per recipient per circle, Redis as a bridge only;
audit tables have no coordinate column; outbox payloads carry ids only; backend and app
logs coordinate-free (privacy-audit.sh); the phone's cache Keystore-encrypted,
account-scoped, wiped on sign-out; no `ACCESS_BACKGROUND_LOCATION`; foreground service
started only from the foreground with a notification and Stop; poll mode on request-billed
hosting so no long-lived connection is opened where it is billed.

Deferred, and to whom: outdoor/driving benchmark and battery-per-hour measurement (owner-run,
harness in place); the Play foreground-service declaration (launch gate); a GiST index on
`latest_locations.point` with a measured plan when the first geometric query exists.

# Phase 19 addendum — the assistant (2026-10-29)

Design: docs/adr/0049. What a model can reach is the threat here. The model itself is not
trusted: it is an untrusted planner that can only *name* a tool, and Cirava decides everything after that.

Controls, each verified by a test named in TESTING.md ("Phase 19"):

- **No path around authorization.** Each of the seven tools calls the existing owning service
  (`LocationService.circleSnapshot`, `TripService.circleTrips`, `SafetyService.circleSafety`,
  `PlannerService.calendar/tasks`, `CircleService.viewOf`) with the authenticated account as
  `actor`, scoped to the one circle in the request; tools take no circle or account input from
  the model. A person who is not an active member is refused **before** the provider is called
  (`a stranger's question never reaches the model`).
- **Data minimisation to the provider.** Tool results sent to the model carry request-local refs,
  labels the person sent, states, times and freshness; no coordinate, accuracy, account id,
  phone, email, message body, contact detail or history (`…coordinates reach the cards but never
  the model` asserts the absence of each, including the raw account ids). There is no messaging,
  contact or history tool at all.
- **Writes need the person.** The only write is a proposed task held in Redis for 10 minutes under
  a key that includes the account, consumed on confirmation, executed by the planner as that
  person (which authorizes again); another account's confirmation is a 404; a second confirmation is
  a 404. No safety, location-grant, messaging or membership action exists for the model.
- **Prompt injection.** Text other members wrote (titles, labels, notes) reaches the model as tool
  data; the system prompt says it is data; the blast radius is bounded by the previous point.
- **Cost and abuse.** 20 questions per account per hour, fail closed; at most 6 tool rounds and
  12 turns of 2 000 characters; the route refuses before reading the body when no provider is
  configured.
- **Secrets.** `ANTHROPIC_API_KEY` is read from the backend environment only, redacted from the
  configuration's `toString`, never in the app or APK; the provider's error text is truncated and
  the key never appears in it (`a provider error becomes a provider failure that does not carry the key`).
- **No transcripts.** No question, answer, label or card is stored or logged. `assistant_tool_calls`
  has account, circle, tool, outcome and time only (asserted by column list), 30-day retention.
  An unknown tool name from the model is recorded as `unknown`, never as the model's text.
- **Honesty.** Cards carry the facts with read times; an answer that consulted nothing is
  marked unchecked; refusals, incompleteness and provider failures are shown as such; the copy
  never says emergency services were contacted.

Not verified, and why: no real provider call has been made (no key exists; doing so costs money
and is the owner's decision). The adapter is verified against a local stand-in speaking the
documented Messages API shapes, which proves the request we build and the replies we parse, not
the live service's acceptance of them.

# Phase 20 addendum — calls (2026-10-30)

Design: docs/adr/0050. Controls, each verified by a test named in TESTING.md ("Phase 20"):

- **Who may call whom** is the evaluator's existing `SendMessage` answer on a direct conversation with
  exactly two active members; a third person gets 404 for the call and for the conversation; the
  callee is checked again at answer time. A circle conversation cannot be called.
- **Media never reaches the server.** WebRTC peer to peer, DTLS-SRTP between the phones. There is no
  recording feature.
- **Session descriptions carry network addresses.** Each is returned only to the participant it is
  for (offer to the callee while ringing; answer to the caller while live), erased the moment the
  call stops being answerable or live (enforced by a CHECK constraint, not only code), never in a
  realtime frame, push, outbox payload or log line (asserted: no `v=0` and no address in the outbox).
  Peer to peer inherently tells each participant the other's address; a relay-only mode is the
  mitigation once a TURN service exists.
- **No dead calls.** Rings expire at 45 s and live calls without a heartbeat for 60 s become Lost —
  on read and on the upkeep pass. One live call per person; simultaneous placements are serialized
  by row locks on both accounts.
- **Relay credentials** (when configured) are one-hour HMAC credentials per person in the coturn
  convention; the shared secret is environment-only and redacted from `toString`.
- **Permissions** for microphone and camera are requested at the moment of placing or answering a
  call; the foreground service starts only while in a call and declares microphone (and camera for
  video) types.

Not verified: calls between different networks (no TURN service exists); background ringing by push
(no FCM credentials); the full-screen incoming notification on a locked phone.

# Phase 22 addendum — production hardening (2026-10-30)

- **Release builds never carry a development address.** The release backend address comes from its own
  setting and must be `https://` (the build fails otherwise); checked: the LAN address occurs 0 times in
  the release APK and bundle. A release that somehow carried another address now has no backend rather
  than crashing at launch, which is what it used to do.
- **Release signing material stays out of the repository**: a keystore is used only when named in
  `local.properties` or the environment.
- **Shrinking verified on a phone** (`releaseCheck`). It found the release would crash on every call
  (WebRTC's native code reaching renamed classes); keep rules fixed it and a shrunk video call connected.
- **Outages are answered as outages.** A database that cannot be reached is a 503 with `Retry-After`,
  not a 500; Redis down refuses writes (fail closed) and serves reads. Drilled (`docs/ops/drills.md`).
- **Retried writes after a crash** no longer lock a key for 24 hours (60-second lease).
- **Restore procedure corrected** after the drill showed the documented one left the application role
  unable to read any table.

Not done: a penetration test (needs an external tester and a hosted staging environment); a dependency
vulnerability scan (no scanner is installed on this machine; the owner's CI should run one).
