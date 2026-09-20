# ADR 0036 — Push wake-ups and the hosted environment

**Status:** Accepted (implemented in Phase 11e; the hosted apply and the on-device FCM and passkey verification await the accounts only the owner can create)
**Date:** 2026-09-19

## Context

After 11d two phones share a circle through the server, but a phone only learns of a change
when it is opened: `CircleSync` pulls on session and foreground. ADR 0017 says a notification
carries no content and ADR 0035 says every state change is already an outbox event with
identifiers only. What was missing was the wire from that event to the other phone, and a
place for the backend to run that is not the developer's LAN — with HTTPS, which the passkey
relying party (ADR 0033) needs before the ceremony can happen on the phone at all. All of it
under the free-first constraint (ROADMAP §3).

## Decision

1. **A push is a wake-up, never a message.** The outbox sink (`PushFanOut`) turns a circle
   event into `{eventId, targetType: "circle", targetId}` and hands it to every live push
   address of every account the circle concerns: the accounts with an `Invited`, `Pending`,
   `Active` or `Suspended` standing, plus whoever the event names (the member who just left or
   was removed, the invitation's recipient) — because their standing just ended and they must
   still hear it. The message is FCM data-only, high priority, one-hour TTL; no notification
   block, so the platform shows nothing by itself. Account events wake nobody. A phone that
   is woken fetches the circle snapshot over its authenticated session and the fact enters
   the cache and the Phase 7 pipeline exactly as a foreground pull would. Duplicate wake-ups
   are harmless by construction, which is the idempotency ADR 0035 asks of a sink.

2. **A push address belongs to a session.** `push_tokens` (V004) holds one token per
   session, unique per token (an install that signs in again moves its token to the new
   session). It is registered by the phone through `PUT /v1/push/token`, rate-limited per
   account, never echoed and never logged. It dies with its session: sign-out, revocation
   and reuse detection delete the row in the same commit as the revocation; the fan-out
   joins on live sessions anyway; and a platform answer that the address is dead
   (`UNREGISTERED`, `INVALID_ARGUMENT`, `SENDER_ID_MISMATCH`) deletes it. A platform that
   cannot take a wake-up now (quota, outage, our credentials) fails the whole event so the
   outbox retries it with backoff and dead-letters it after the configured attempts — a
   dead letter raises an alert, nothing is dropped silently.

3. **FCM is spoken directly, with the JDK's crypto.** `FcmPushSender` signs the RS256
   service-account assertion itself, exchanges it for a bearer token cached until a minute
   before expiry, and posts to the HTTP v1 API. No Firebase Admin SDK on the server, no
   Firebase products on the phone but messaging, no `google-services.json` in the tree: the
   app initialises Firebase by hand from four values in `local.properties`, disables token
   auto-init and delivery-metrics export, and reports `PushState.Unavailable` honestly when
   the values are absent. The service account JSON reaches the process only through the
   environment (`CIRAVA_FCM_SERVICE_ACCOUNT_JSON`, from Secret Manager) or a mounted file.

4. **The phone's gateway is one class and it tells the truth.** `PushGateway` registers the
   token whenever a session and a token both exist, again on every rotation and every new
   session, with backoff while the server is unreachable, and exposes `PushState` (signed
   out / awaiting token / registering / registered since / unavailable with the reason) —
   shown as one line on the account screen, never with a token or a project id in it.
   `CiravaMessagingService` parses only a well-formed identifiers-only payload, runs the
   fetch on the platform's thread within an eight-second budget so the fact — and any
   notification the Phase 7 policy posts — is in place before the process may sleep, then
   announces the wake-up.

5. **The outbox nudges itself after every commit, inline where CPU is scarce.**
   `Db.transaction` gained after-commit hooks; `OutboxWriter.append` registers one that runs
   `OutboxNudge` once the connection is back in the pool. Locally the nudge kicks the polling
   loop so delivery does not wait for the interval. On Cloud Run with request-based billing
   (the free allowance) CPU exists only while a request is in flight, so
   `CIRAVA_OUTBOX_DISPATCH_INLINE=true` makes the nudge run one dispatch pass in the request
   itself, bounded by a timeout, before the request answers; the loop remains the safety net
   for retries and for anything the inline pass ran out of time for. An always-on instance
   would have been simpler and is not free.

6. **The hosted environment is code, on free allowances, with secrets only in Secret
   Manager.** `infra/cloud/terraform` declares Cloud Run (scale to zero, one region, a
   `migrate` job for the deliberate migration step), Neon PostgreSQL 17 with PostGIS, Upstash
   Redis over TLS, Artifact Registry with a retention policy, the uptime check, a log-based
   alert on `outbox.dead_lettered`, and a $5 budget that emails at 20 %. The database and
   cache credentials flow from the providers into Secret Manager; the pepper, the Brevo key
   and the FCM service account are added by the owner with `gcloud` and never touch the
   tree. `BackendConfig` refuses to serve a hosted profile on `local` email or push, or on
   `fcm` without credentials; production refuses anything but `fcm`. Email is Brevo's REST
   API behind the same `TransactionalEmailProvider` as the local sink. The exact services and
   their limits are in `infra/cloud/README.md`.

7. **Backups are two-layered and one is yours.** Neon's point-in-time history covers the
   platform's window; `infra/cloud/scripts/backup.sh` makes the off-site copy (`pg_dump`
   through a container, GPG-encrypted before it touches disk) and is to be run before every
   production migration. A restore drill is a restore into a fresh branch followed by
   `backend migrate` reporting nothing to do.

## Alternatives considered

- **Content in the push** — rejected: it would put circle facts on lock screens and in
  other apps' listeners (ADR 0017) and bypass the server's per-caller view (ADR 0034).
- **Firebase Admin SDK on the server** — rejected: a large dependency for one signed JWT and
  one POST; the JDK does both, testably, against a scripted Google.
- **The Google services Gradle plugin and `google-services.json`** — rejected: it would
  commit project identifiers to the tree and pull in more Firebase than messaging.
- **A Cloud Run instance with CPU always allocated** — rejected: it is what the outbox loop
  would like and it is not within the free allowance; the inline nudge keeps the free path
  honest and the loop as the net.
- **Deriving recipients only from live standings** — rejected: the person who just left
  would never be told; the event names them and they are woken once more.

## Consequences

- SECURITY.md's remote-push row flips to IMPLEMENTED; the invitation-delivery row gains the
  push half; TESTING.md gains the push suites.
- `BackendIdentityDeviceTest`'s passkey ceremony and `PushDeviceTest`'s real FCM delivery are
  the two things this phase leaves to be verified on the hosted environment: the first needs
  the HTTPS RP id and asset links, the second the Firebase project. Both need accounts only
  the owner can create; the steps are written down in `infra/cloud/README.md`.
- The backend image is built by `infra/cloud/scripts/build-image.sh`; the Dockerfile's build
  stage is proven here (`CIRAVA_BACKEND_ONLY=true`) but the image was not built on this
  machine (no room on its system disk on the day).
- Phase 12 gets its wake-ups for free: a location-sharing change is an outbox event about a
  circle, and the same fan-out wakes the same phones.
