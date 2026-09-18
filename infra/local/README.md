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
`CIRAVA_BACKEND_BASE_URL` for the app build (never commit an address). Everything is the
`local` profile; `CIRAVA_PROFILE=production` refuses these defaults.

Reset the database (for example after editing a not-yet-committed migration):
`docker compose -f infra/local/docker-compose.yml down -v`. Once a migration is
committed it is never edited — Flyway refuses a changed checksum — a new `V###` file
follows it.

`./gradlew :backend:installDist` produces `backend/build/install/backend/bin/backend[.bat]`
(the Windows script uses a wildcard classpath; the literal one exceeds cmd's line limit).
