# Drills (Phase 22)

Run on the developer machine against the local stack (Docker PostgreSQL 17 + PostGIS 3.5, Redis 8.4,
the backend from `:backend:installDist`). They rehearse procedures; they say nothing about the hosted
environment's capacity or its provider's failure modes, which must be drilled again once it exists.

## Failure drills — `node infra/local/failure-drills.mjs` (2026-10-30)

| Check | Result |
|---|---|
| Redis stopped: readiness | 503, `redis: unavailable` |
| Redis stopped: reads | served (200 in 79 ms) — rate limits fail open for reads |
| Redis stopped: writes | refused with 503 and `Retry-After: 5` — fail closed |
| Redis restarted | writes succeed again after 2.9 s, no backend restart |
| PostgreSQL stopped: readiness | 503, `database: unavailable` (5.0 s: the pool's connection timeout) |
| PostgreSQL stopped: reads and writes | **first run: 500** — a database outage reported as "our bug"; **fixed**: 503 with `Retry-After: 5`, within 5.0 s, never a hang or a false success |
| PostgreSQL restarted | reads and writes succeed again after 3.7 s, no backend restart |

11/11 after the fix. `ApiErrors.isDatabaseUnavailable` (connection unobtainable, or SQLSTATE class 08)
decides; a constraint violation stays a 500. `DatabaseUnavailableTest` pins both.

## Crash safety of retried writes (found by reading, 2026-10-30)

The idempotency claim, the operation and the recorded outcome are three transactions. A process that
died between them left the key "in progress", and every retry of that request was answered
`409 Conflict` for 24 hours — even when the operation never ran. **Fixed:** a key with no outcome after
60 s (`IN_FLIGHT_LEASE`, longer than any request may run) is taken over by a retry of the *same*
request; a different request still conflicts. `IdempotencyTest` covers the lease. **Closed 2026-10-30:** creating a circle now derives the circle id from the creator and the idempotency
key, so a retry after such a crash answers with the circle already made (`CircleCreateCrashWindowTest`,
which fails without the fix). Every write is now deduplicated by an id the client chose or derived from its key.

## Restore drill — `bash infra/local/dr-restore-drill.sh` (2026-10-30)

| Step | Result |
|---|---|
| Backup (`pg_dump --format=custom --no-owner --no-privileges`, as `backup.sh` does) | 1.8 s, 209 KB |
| Restore into an empty database | 5.7 s |
| Row counts, every table | identical — 50 tables, 519 rows |
| A backend on the restored database | ready in 8.9 s; the device test account signed in and read its circle "Offline gate" |
| Total | 24.5 s |

**First run failed, and that is the finding:** restored the way `backup.sh` used to print (as the
administrator with `--no-owner`, grants afterwards), every table was owned by the administrator and the
application role was refused on all of them (`permission denied for table accounts`). The corrected
procedure — database owned by `cirava_migrator`, `grant-app-role.sql` first, `pg_restore
--role=cirava_migrator` — is now in the drill, in `backup.sh`'s printed instructions, and in the
runbooks.

## Production restore drill, from the Oracle bucket (2026-11-24)

`infra/oracle/fetch-backup.mjs latest` on the PC, then `infra/selfhost/scripts/restore-drill.sh` on the standby
(x86, 1 GB; production is ARM). Own database, Redis and backend on a Docker network with no route out, so
nothing could reach production or send anything. The dump was taken by the new backup job and uploaded by the
new uploader minutes before; production kept serving throughout.

| Check | Result |
|---|---|
| Download from the bucket | 194,761 bytes, stored checksum matches, sha256 `fe5330dd…5efe77` |
| Restore into an empty database (`--exit-on-error`) | no error, 4 s |
| Tables / rows | 52 / 95, identical to production table by table |
| Migrations | 25 of 25 recorded as applied, V025 |
| Foreign keys | all 93 re-validated against the restored rows |
| `cirava_app` | not superuser, cannot create anything |
| The backend build running in production, on the restored data | ready in 25 s on 1/8 CPU |
| A restored account | signed in with an email code; its circle readable |
| A made-up token / a new account asking for that circle | 401 / refused |
| Total | 131 s |

The first run reported 1 foreign key instead of 93: the loop's own input was being eaten by `docker exec -i`.
Fixed and rerun before the result was accepted. The downloaded dump and both copies were deleted afterwards.

**Found on the way:** the dump of 22 November 07:50 in the bucket is zero bytes. The server had just rebooted,
PostgreSQL was not accepting connections, and the old job left its empty output as that day's backup, which was
then uploaded and counted. `scripts/backup.sh` validates before naming a dump, retries, and never counts or
uploads an unreadable one; `scripts/test-backup.sh` (15 checks, including this case) pins it.

## Load — `./gradlew :backend:loadBaseline` (2026-10-30)

50 virtual users for 60 s: **9,315 requests, 0 failed** (the gate). Throughput 155 req/s and p50 around
200 ms, against 365 req/s and around 75 ms in the 2026-09-20 baseline. That baseline was taken on this
project's previous machine (Windows 11, before the 2026-10-28 rebuild, without the 2.5 GB cap on the
Docker VM).

**Load comparison — machine, not code.** The same harness on the start-of-session commit (`c5d85a8`, before
Phases 19–22) on this machine: 9,916 requests, 0 failed, 165 req/s, `GET /v1/circles` p50 195 ms, `GET /v1/account`
p50 215 ms. The current code: 155 req/s, p50 207 ms and 207 ms. Within about 6 %, inside run-to-run noise on a
laptop also running Docker; the drop from the September figures is the machine. The new figures are the
baseline for this machine (`docs/ops/load-baseline.md`).

## Release build on the phone — `releaseCheck` (2026-10-30)

The release build exactly as shrunk, installed beside the debug app:

| Check | Result |
|---|---|
| Starts, onboarding, email sign-in, circles load | yes — Hilt, serialization and networking survive R8 |
| Privacy & data | the server's counts (2 messages, 6 calls), as in the debug build |
| A video call | **crashed the process**: WebRTC's native library looks Java classes up by name and R8 had renamed them (`JNI DETECTED ERROR IN APPLICATION: java_class == null` in `JNI_OnLoad`). The library ships no keep rules. **Fixed** with keep rules for `org.webrtc` and `org.jni_zero` (`app/src/main/keepRules/rules.keep`); re-verified below. |
| Video call after the fix | connected; the browser decoded 152 frames from the shrunk app's camera, audio both ways; the phone said "Connected" only once its peer connection did; no crash in the crash buffer |

The same rules are in the release build and bundle (rebuilt 2026-10-30 13:14), which had the same defect: a release shipped before this would have crashed on every call.

## Release build on the phone, again — releaseCheck (2026-10-30, evening)

With the map as the home screen, the shrunk build **crashed on every launch** right after sign-in:
`IllegalAccessException: ...navigation.internal.alt.k is not accessible from doa`. R8 had moved the
Navigation SDK class `navigation.internal.alt.ax` out of its package (to the top-level `doa`), and that
class builds a package-private sibling by reflection. The Phase 22 check never opened the map, and the
debug build never shrinks, so nothing else could see it. A first suspicion (the protobuf-javalite
security bump) was ruled out by rebuilding without it: same crash. **Fixed** with a keep rule for
`com.google.android.libraries.navigation.**` (`app/src/main/keepRules/rules.keep`); APK 107.8 → 113 MB.

Re-verified on the phone with the protobuf pin restored (installed APK md5 = build output): map home,
Circles, Safety, Messages, You, Membership (Play Billing under R8), the name dialog and Emergency
contacts all render; the map left open 30 s; **0 crashes, 0 reflection or JNI errors** in the log.
