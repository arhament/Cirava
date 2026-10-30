#!/usr/bin/env bash
# Disaster-recovery restore drill (Phase 22), run against the local stack.
#
#   bash infra/local/dr-restore-drill.sh
#
# Does what infra/cloud/scripts/backup.sh does to the hosted database — a custom-format pg_dump with
# --no-owner --no-privileges — then the restore that script prints: into a brand-new, empty database,
# followed by infra/cloud/scripts/grant-app-role.sql. It then compares every table's row count between
# the original and the restore, starts a second backend on port 8081 against the restored database
# with migrations off, and reads a known account's circles through the API.
#
# Prints how long each step took. Leaves the original database untouched; drops the drill database at
# the end. Local development data only — never point it at a hosted database.
set -euo pipefail
# Container paths (/tmp/...) must reach docker exec untouched by Git Bash on Windows.
export MSYS_NO_PATHCONV=1
PG=cirava-local-postgres-1
SRC=cirava
DRILL=cirava_drill
HERE="$(cd "$(dirname "$0")" && pwd)"; ROOT="$(cd "$HERE/../.." && pwd)"
psql() { docker exec -i "$PG" sh -c 'psql -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -tA "$@"' -- "$@"; }
now() { date +%s%3N; }
step() { echo "$(printf '%-44s' "$1") $2"; }

counts() {
  psql -d "$1" -F' ' <<'SQL'
SELECT 'SELECT ''' || table_name || ''', count(*) FROM ' || table_name || ';' FROM information_schema.tables
WHERE table_schema = 'public' AND table_type = 'BASE TABLE' AND table_name <> 'spatial_ref_sys' ORDER BY table_name
\gexec
SQL
}

t0=$(now)
docker exec "$PG" sh -c 'pg_dump -U "$POSTGRES_USER" --format=custom --no-owner --no-privileges -d '"$SRC"' -f /tmp/drill.dump'
size=$(docker exec "$PG" stat -c %s /tmp/drill.dump)
step "backup (pg_dump, custom format)" "$(( $(now) - t0 )) ms, $size bytes"

t1=$(now)
psql -d postgres -c "DROP DATABASE IF EXISTS $DRILL" >/dev/null
# The procedure this drill proved (2026-10-30). Restoring as the superuser with --no-owner and granting
# afterwards left every table owned by the superuser and the application role unable to read any of
# them ("permission denied for table accounts"). Instead: the new database is owned by the migrator,
# the default grants go in first, and the restore runs AS the migrator, so each table is created with
# the application role's privileges already on it.
psql -d postgres -c "CREATE DATABASE $DRILL OWNER cirava_migrator" >/dev/null
psql -d "$DRILL" -c "CREATE EXTENSION IF NOT EXISTS postgis" >/dev/null
docker exec -i "$PG" sh -c 'psql -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d '"$DRILL"' -q' < "$ROOT/infra/cloud/scripts/grant-app-role.sql" >/dev/null
docker exec "$PG" sh -c 'pg_restore -U "$POSTGRES_USER" --no-owner --role=cirava_migrator --dbname='"$DRILL"' /tmp/drill.dump' 2>&1 \
  | grep -viE "already exists|errors ignored on restore|while PROCESSING|Command was" || true
step "restore into an empty database + grants" "$(( $(now) - t1 )) ms"

a=$(counts "$SRC"); b=$(counts "$DRILL")
if [ "$a" = "$b" ]; then step "row counts, every table" "identical ($(echo "$a" | wc -l) tables, $(echo "$a" | awk '{s+=$2} END {print s}') rows)"
else echo "ROW COUNTS DIFFER"; diff <(echo "$a") <(echo "$b"); exit 1; fi

t2=$(now)
PORT=8081 CIRAVA_DB_JDBC_URL="jdbc:postgresql://localhost:5432/$DRILL" CIRAVA_DB_MIGRATE_ON_START=false CIRAVA_EMAIL_PROVIDER=local \
  "$ROOT/backend/build/install/backend/bin/backend$( [ -f "$ROOT/backend/build/install/backend/bin/backend.bat" ] && echo .bat )" -port=8081 > "${TEMP:-/tmp}/cirava-drill-backend.log" 2>&1 &
pid=$!
for i in $(seq 1 90); do curl -sf http://127.0.0.1:8081/health/ready >/dev/null 2>&1 && break; sleep 1; done
step "a backend serving the restored database" "$(( $(now) - t2 )) ms to ready"
CIRAVA_BASE=http://127.0.0.1:8081 node "$(cygpath -w "$HERE/dr-read-check.mjs" 2>/dev/null || echo "$HERE/dr-read-check.mjs")"
status=$?
# The drill backend is a child of this script; stop it by its port so nothing is left behind.
powershell.exe -NoProfile -Command "\$p=(Get-NetTCPConnection -LocalPort 8081 -State Listen -ErrorAction SilentlyContinue).OwningProcess | Select-Object -First 1; if (\$p) { Stop-Process -Id \$p -Force }" 2>/dev/null || kill "$pid" 2>/dev/null || true
psql -d postgres -c "DROP DATABASE IF EXISTS $DRILL WITH (FORCE)" >/dev/null
docker exec "$PG" rm -f /tmp/drill.dump
step "total" "$(( $(now) - t0 )) ms"
exit $status
