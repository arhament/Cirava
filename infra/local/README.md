# Local stack

```
docker compose -f infra/local/docker-compose.yml up -d
./gradlew :backend:run
```

PostgreSQL 17 + PostGIS 3.5 on `127.0.0.1:5432` (database `cirava`; owner/migrator
`cirava_migrator`, application role `cirava_app`, both with the local-only password
`cirava-local-only`), Redis 8 on `127.0.0.1:6379` (ephemeral, no persistence), Jaeger 2 on
`http://127.0.0.1:16686` receiving OTLP on 4317/4318.

`cirava_migrator` is the image's bootstrap superuser here and only here; in any hosted
environment it is the database *owner*, never a superuser, and `cirava_app` is created
by the same `postgres-init/01-roles.sql` before the first migration. The backend's pool
always connects as `cirava_app` (DML only — `MigrationsTest` proves it).

The backend listens on `0.0.0.0:8080` so the Xiaomi can reach it over the LAN; set
`CIRAVA_BACKEND_BASE_URL=http://<pc-lan-ip>:8080` in `local.properties` for the app
build (never commit an address; debug builds allow cleartext, release builds refuse a
non-HTTPS address). Everything is the `local` profile; `CIRAVA_PROFILE=production`
refuses these defaults.

## Development topology, and why USB is not part of it

```
Xiaomi  ──Wi-Fi──▶  192.168.18.50:8080 (Windows PC, Wi-Fi adapter)  ──▶  Cirava backend (0.0.0.0:8080)
                                                                          └──▶  127.0.0.1:5432 Postgres · 127.0.0.1:6379 Redis (Docker)
```

Production is unchanged and unrelated: `Xiaomi ──Internet──▶ Cloud Run ──▶ Postgres/Redis`.

**USB carries no Cirava traffic, and never has.** Verified rather than assumed: there is no
`adb reverse` or `adb forward` anywhere in the repository and none configured on the machine
(`adb reverse --list` and `adb forward --list` are both empty); there is no `10.0.2.2` (the
emulator's host alias) anywhere; the only `localhost` in the app's sources is inside a JVM unit
test. The debug build's `BACKEND_BASE_URL` is the PC's **LAN IP**, and the phone's own routing
table sends that address out of `wlan0`. Unplugging the cable therefore changes nothing about
the network path.

What USB *does* provide is `adb`, and three things have been reached only through it. Two are
test-only and one is a trap:

| Over adb today | Needed without USB? |
|---|---|
| `appops set com.cirava.app 10021 allow` (MIUI background pop-up) | **No.** It is needed only because instrumentation starts the activity with no foreground UI, which MIUI treats as a background start. A person tapping the launcher icon is a foreground start. Test-only |
| `pm grant … POST_NOTIFICATIONS` | **No.** The app asks for it itself, with a rationale, in notification settings. The grant is a test shortcut |
| `pm clear com.cirava.app` | **Not a requirement — a hazard.** It wipes the session and every runtime grant, so the app afterwards looks "broken" (signed out, no notifications) with no connection to USB at all. The device suite clears data; after a suite run, expect to sign in again |

**The firewall is program-scoped, not port-scoped.** There is no inbound rule for port 8080.
Inbound traffic reaches the backend because an **application** rule allows
`C:\Program Files\Android\Android Studio\jbr\bin\java.exe` — and `JAVA_HOME` points at that
JBR, so `run-backend.sh` → `backend.bat` runs exactly that binary. Consequences worth knowing:

- The Wi-Fi network is classified **Public**, and the rule covers the Public profile, so it
  works — but a *different* JDK would have no rule and would be blocked silently, appearing as
  a connection timeout on the phone with a perfectly healthy backend. If `JAVA_HOME` ever moves,
  add a rule for the new binary (`New-NetFirewallRule -DisplayName "Cirava backend 8080" -Direction Inbound -Action Allow -Protocol TCP -LocalPort 8080 -Profile Private,Public`),
  never disable the firewall.
- ICMP is blocked on the Public profile, so **`ping` from the phone to the PC fails even when
  the backend is perfectly reachable**. Never use ping to judge this path; connect to 8080.

**The usual actual cause of "Cirava stopped working" is that the stack is down.** The backend
needs Postgres and Redis, which run in Docker; if Docker is not running, nothing is listening on
8080 and every request fails regardless of the cable. Check in this order:

```
docker ps                                   # engine up?
netstat -ano | findstr :8080                # backend listening?
adb shell "echo | nc -w 3 192.168.18.50 8080"   # phone reaching it over Wi-Fi? (traffic goes over wlan0)
```

Sign-in locally: codes go to the in-memory mail sink instead of a mailbox. Read the
last code for an address with `GET /v1/_local/mail?to=<address>` (this route exists
only in the `local` profile). Identity settings and their environment overrides:
`CIRAVA_AUTH_PEPPER` (a real secret of ≥ 32 chars in staging/production),
`CIRAVA_WEBAUTHN_RP_ID` / `CIRAVA_WEBAUTHN_ORIGINS` / `CIRAVA_ANDROID_CERT_SHA256`
(the public host, the app origins, the signing-certificate fingerprints for
`/.well-known/assetlinks.json`), `CIRAVA_EMAIL_PROVIDER` (`local` here; `brevo` hosted),
`CIRAVA_PUSH_PROVIDER` (`local` here: wake-ups are recorded, readable per token at
`GET /v1/_local/push?token=<token>` for the device tests; `fcm` hosted), and the TTLs
(`CIRAVA_AUTH_*_TTL_SECONDS`), and the location cloud's `CIRAVA_REALTIME_MODE` (`websocket`
here — the WebSocket at `/v1/realtime`; `poll` on request-billed hosting) and
`CIRAVA_LOCATION_HISTORY_DAYS` / `_SPACING_SECONDS` / `_MAX_POINTS` (1 / 300 / 400). The hosted
environment is `infra/cloud/README.md`.

**Sign-in codes in a real inbox (Phase 12 decision: Brevo).** The local backend sends codes to
the in-memory sink by default; to receive them in Gmail while developing on the phone, create a
free Brevo account, verify your sender address, copy `infra/local/local.env.example` to
`infra/local/local.env` (git-ignored), fill in `CIRAVA_EMAIL_PROVIDER=brevo`, the API key and the
verified sender, and start the backend with `bash infra/local/run-backend.sh` (it sources the
file, raises the LAN sign-in limit to 40 and writes logs to the temp directory). The values never
go into source, docs, chat or logs: the backend log carries `email.brevo status=<http status>`
and Brevo's error code, nothing else. **`/v1/_local/mail` exists only with `provider=local`**
(it reads the in-memory sink, which a real provider replaces), so the device suite — twelve
sign-ins per run, to test addresses — runs against the sink backend; a Brevo-configured backend
is for the live inbox test only, never for the suite.

Reset the database (for example after editing a not-yet-committed migration):
`docker compose -f infra/local/docker-compose.yml down -v`. Once a migration is
committed it is never edited — Flyway refuses a changed checksum — a new `V###` file
follows it.

`./gradlew :backend:installDist` produces `backend/build/install/backend/bin/backend[.bat]`
(the Windows script uses a wildcard classpath; the literal one exceeds cmd's line limit).

## Validating messaging and safety between two accounts (Phase 16)

`two-account-validation.mjs` exercises the flows a single client cannot: one account sends and another
receives, replies come back, a recipient goes offline and catches up by its cursor, an edit, a
delete-for-everyone, a reaction, a read position, a stranger being refused, and the safety endpoints
end to end. It needs nothing but Node and a running backend — no Gradle, no device:

```bash
docker compose -f infra/local/docker-compose.yml up -d
CIRAVA_EMAIL_PROVIDER=local bash infra/local/run-backend.sh &
node infra/local/two-account-validation.mjs
```

It signs in through the in-memory mail sink and **aborts** if `/v1/_local/mail` does not answer, so it
cannot send real email whatever `local.env` says. Every message body and safety note it writes carries
the sentinel `ZZSENTINEL`, which is what makes the companion scan exact:

```bash
infra/local/privacy-audit-messaging.sh "$TEMP/cirava-backend.log" "$TEMP/cirava-backend.err" logcat.txt
```

That scan looks for the sentinel in the backend log, its stderr, a device logcat, `outbox_events`,
`conversation_changes`, Redis values and the audit tables — and then asserts the sentinel **did** reach
`messages.body` and `safety_sessions.note`, because a privacy scan over an empty database passes for
the wrong reason. It complements `privacy-audit.sh`, which predates messaging and covers coordinates,
tokens and the location tables.

Both print counts and never the matches: printing a hit would put the thing being looked for into the
output. Two false positives are worth knowing about, since each looked like a product defect first: a
single-decimal coordinate pattern matches an ISO timestamp's fractional seconds, and `code[=: ][0-9]{6}`
matches MIUI's own `mHashCode=155062186` on launcher lines that name Cirava by intent component.

## Maps and Places key (Phase 13, docs/adr/0042)

The map's tiles and place search need one Google Maps Platform key. Without it the app
still works: the map screen says "Map isn't configured on this build", search is not
offered, and every other state (people, saved places, kinds) is verified without it.

**Google Cloud, once, by the owner:**

1. A project with **billing enabled** (Maps Platform requires it; the monthly credit
   covers development traffic).
2. Enable **Maps SDK for Android** and **Places API (New)** — not the legacy Places API.
3. Create an API key and restrict it:
   - Application restriction **Android apps**: package `com.cirava.app` + the SHA-1 of the
     signing certificate. Debug builds use the debug keystore's fingerprint
     (`keytool -list -v -keystore ~/.android/debug.keystore -alias androiddebugkey -storepass android`);
     a release build needs the release certificate's fingerprint added, or a separate key.
   - API restriction: exactly the two APIs above.
4. Protection: a **budget alert** on the project, and per-API **quotas** in the console
   (Maps SDK map loads per day; Places autocomplete requests and details per day; a
   figure a few times the expected daily use). Watch "Metrics" per API for a week after
   any release.

**On this machine:** put `MAPS_API_KEY=<the key>` in `local.properties` (git-ignored; it
already holds `sdk.dir` and `CIRAVA_BACKEND_BASE_URL`), then rebuild. The value reaches
the manifest placeholder `com.google.android.geo.API_KEY` and, from there, the Places
SDK's one initialisation call. It is never in source, `BuildConfig`, logs, screenshots or
chat; an Android-restricted key is billable but not a server secret — the restriction is
what limits abuse.

**Verifying the restriction without the console.** An Android-restricted key refuses a
plain HTTPS call, so this must **fail** with `REQUEST_DENIED`:

```
curl -s -X POST "https://places.googleapis.com/v1/places:searchText"   -H "Content-Type: application/json" -H "X-Goog-Api-Key: $MAPS_API_KEY"   -H "X-Goog-FieldMask: places.id" -d '{"textQuery":"school"}'
```

If it returns places, the key has **no application restriction**: anyone holding it can
bill the project. Restrict it before using it anywhere but a throwaway project.

**Production:** the release key is restricted to the release certificate's SHA-1 and
lives in the release build's `local.properties` (CI secret) only. If an Android-restricted
key ever proves insufficient, the escalation is a server-side Places proxy with its own
rate limits — not a looser key.

**What each request costs:** autocomplete and details are billed per request and, for
details, per field. The app requests exactly four fields (id, display name, location,
formatted address), sends one session token per search so autocomplete + details bill
as a session, debounces typing (300 ms, ≥ 3 characters), deduplicates identical queries,
never searches in the background, and never resolves the same place twice in a search.
Map loads are billed per map initialisation; the map is created once per screen visit.
