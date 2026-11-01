#!/bin/sh
# Runs once, when the database volume is first created. The same least-privilege split as
# infra/local: the migrator owns the schema; the application role can only read and write rows.
# Its password comes from .env (CIRAVA_DB_PASSWORD), never from this file.
set -eu
psql -v ON_ERROR_STOP=1 -v app_password="$CIRAVA_APP_DB_PASSWORD" --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" <<'SQL'
CREATE ROLE cirava_app LOGIN PASSWORD :'app_password';
GRANT CONNECT ON DATABASE cirava TO cirava_app;
GRANT USAGE ON SCHEMA public TO cirava_app;
ALTER DEFAULT PRIVILEGES FOR ROLE cirava_migrator IN SCHEMA public GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO cirava_app;
ALTER DEFAULT PRIVILEGES FOR ROLE cirava_migrator IN SCHEMA public GRANT USAGE, SELECT ON SEQUENCES TO cirava_app;
SQL
