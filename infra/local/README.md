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
