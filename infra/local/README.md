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
free Brevo account, verify your sender address, and start the backend with
`CIRAVA_EMAIL_PROVIDER=brevo CIRAVA_EMAIL_API_KEY=<key> CIRAVA_EMAIL_FROM_ADDRESS=<verified address>`.
The device tests keep reading codes from `/v1/_local/mail`, which exists whatever provider sends.

Reset the database (for example after editing a not-yet-committed migration):
`docker compose -f infra/local/docker-compose.yml down -v`. Once a migration is
committed it is never edited — Flyway refuses a changed checksum — a new `V###` file
follows it.

`./gradlew :backend:installDist` produces `backend/build/install/backend/bin/backend[.bat]`
(the Windows script uses a wildcard classpath; the literal one exceeds cmd's line limit).
