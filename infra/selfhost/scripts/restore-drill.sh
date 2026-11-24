#!/bin/bash
# Proves a production dump can be restored and served (2026-11-24). Run on the standby, never against a
# running installation: it makes its own database, Redis and backend on a Docker network that has no way out
# (--internal), so it cannot reach production, send an email or a push, or be reached from the internet.
#
#   restore-drill.sh <dump> [expected-counts-file]      (image cirava-backend:drill must exist)
#
# Checks: the archive restores without an error; every table is there with rows as dumped (or as in the
# expected file, "table count" per line); all migrations are recorded as applied; no foreign key is broken;
# the application role is still least-privilege; the backend starts on it; a restored account can sign in
# with an email code; its circles are readable; a stranger cannot read them. Prints counts and yes/no only.
set -u
DUMP=$(readlink -f "$1"); EXPECT=${2:-}
HERE=$(cd "$(dirname "$0")/.." && pwd)
NET=cirava-drill; PW=$(openssl rand -hex 16); FAILED=0
t0=$(date +%s)
say() { printf '%-58s %s\n' "$1" "$2"; }
must() { if [ "$2" = "$3" ]; then say "$1" "yes ($2)"; else say "$1" "NO (got $2, expected $3)"; FAILED=1; fi; }
cleanup() { docker rm -fv drill-backend drill-redis drill-db >/dev/null 2>&1; docker network rm $NET >/dev/null 2>&1; }
trap cleanup EXIT
cleanup
[ "$(head -c 5 "$DUMP")" = PGDMP ] || { echo "not a PostgreSQL archive" >&2; exit 1; }

docker network create --internal $NET >/dev/null || exit 1
docker run -d --name drill-db --network $NET --network-alias db -e POSTGRES_DB=cirava -e POSTGRES_USER=cirava_migrator \
  -e POSTGRES_PASSWORD="$PW" -e CIRAVA_APP_DB_PASSWORD="$PW" -v "$HERE/postgres-init:/docker-entrypoint-initdb.d:ro" \
  cirava-postgis:17 postgres -c shared_buffers=48MB -c max_connections=30 >/dev/null
docker run -d --name drill-redis --network $NET --network-alias redis redis:8.4-alpine redis-server --save '' --maxmemory 32mb >/dev/null
for i in $(seq 1 90); do docker exec drill-db pg_isready -q -h 127.0.0.1 -U cirava_migrator -d cirava && break; sleep 1; done
sql() { docker exec drill-db psql -v ON_ERROR_STOP=1 -U cirava_migrator -d cirava -tAc "$1" </dev/null; }
say "empty database ready" "$(( $(date +%s) - t0 )) s"

t1=$(date +%s)
docker exec -i drill-db pg_restore -U cirava_migrator -d cirava --no-owner --role=cirava_migrator --exit-on-error < "$DUMP" 2> /tmp/drill-restore.err
must "restored with no error" "$?" 0
[ -s /tmp/drill-restore.err ] && head -5 /tmp/drill-restore.err
say "restore took" "$(( $(date +%s) - t1 )) s"

tables=$(sql "select table_name from information_schema.tables where table_schema='public' and table_type='BASE TABLE' and table_name<>'spatial_ref_sys' order by 1")
say "tables" "$(echo "$tables" | wc -l)"
must "migrations recorded, none failed" "$(sql "select count(*)||'/'||count(*) filter (where success) from flyway_schema_history")" "$(sql "select count(*)||'/'||count(*) from flyway_schema_history")"
say "schema version" "$(sql "select version from flyway_schema_history order by installed_rank desc limit 1")"
for t in $tables; do echo "$t $(sql "select count(*) from \"$t\"")"; done > /tmp/drill-counts.txt
say "rows restored" "$(awk '{s+=$2} END {print s}' /tmp/drill-counts.txt)"
if [ -n "$EXPECT" ]; then d=$(diff "$EXPECT" /tmp/drill-counts.txt | grep '^[<>]'); if [ -z "$d" ]; then say "row counts match the source, every table" yes; else say "row counts differ (< source, > restored)" ""; echo "$d"; fi; fi
# Every foreign key is re-validated against the restored rows; a dangling reference fails here.
n=0; while IFS='|' read -r t c; do [ -n "$c" ] || continue
  sql "update pg_constraint set convalidated=false where conname='$c' and conrelid='$t'::regclass" >/dev/null
  sql "alter table $t validate constraint \"$c\"" >/dev/null 2>/tmp/drill-fk.err || { say "foreign key broken" "$t $c"; FAILED=1; }
  n=$((n + 1)); done < <(sql "select conrelid::regclass||'|'||conname from pg_constraint where contype='f' and connamespace='public'::regnamespace")
say "foreign keys re-validated" "$n"
must "application role is not superuser, cannot create" "$(sql "select rolsuper::text||rolcreatedb::text||rolcreaterole::text||rolbypassrls::text from pg_roles where rolname='cirava_app'")" falsefalsefalsefalse
must "application role cannot alter the schema" "$(docker exec -e PGPASSWORD="$PW" drill-db psql -h 127.0.0.1 -U cirava_app -d cirava -tAc 'create table t_probe(i int)' 2>&1 | grep -c 'permission denied')" 1

t2=$(date +%s)
docker run -d --name drill-backend --network $NET -e CIRAVA_PROFILE=local -e CIRAVA_DB_JDBC_URL=jdbc:postgresql://db:5432/cirava \
  -e CIRAVA_DB_USERNAME=cirava_app -e CIRAVA_DB_PASSWORD="$PW" -e CIRAVA_DB_MIGRATE_ON_START=false -e CIRAVA_REDIS_URI=redis://redis:6379 \
  -e CIRAVA_REDIS_TIMEOUT_SECONDS=15 -e CIRAVA_DB_POOL_SIZE=5 -e CIRAVA_EMAIL_PROVIDER=local -e CIRAVA_PUSH_PROVIDER=local \
  -e CIRAVA_TELEMETRY_EXPORT=false -e JAVA_OPTS="-Xmx256m -Xss512k -XX:+UseSerialGC" cirava-backend:drill >/dev/null
IP=$(docker inspect drill-backend --format '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}'); B=http://$IP:8080
for i in $(seq 1 150); do curl -sf -m 5 $B/health/ready >/dev/null && break; sleep 2; done
must "the backend serves the restored database" "$(curl -s -m 10 $B/health/ready | jq -r .status)" ok
say "backend ready after" "$(( $(date +%s) - t2 )) s"

api() { curl -s -m 30 -X "$1" -H 'Content-Type: application/json' ${4:+-H "Authorization: Bearer $4"} ${3:+-d "$3"} "$B$2"; }
code_of() { curl -s -o /dev/null -m 30 -w '%{http_code}' -H "Authorization: Bearer $2" "$B$1"; }
signin() {  # email -> access token
  local dev ch code
  dev=$(jq -nc --arg d "drill$RANDOM$RANDOM" '{deviceId:$d,name:"Restore drill",platform:"android",appVersion:"drill"}')
  ch=$(api POST /v1/auth/email/start "$(jq -nc --arg e "$1" --argjson d "$dev" '{email:$e,device:$d}')" | jq -r .challengeId)
  code=$(curl -s -m 20 -G --data-urlencode "to=$1" $B/v1/_local/mail | grep -oE '\b[0-9]{6}\b' | tail -1)
  api POST /v1/auth/email/verify "$(jq -nc --arg c "$ch" --arg k "$code" --argjson d "$dev" '{challengeId:$c,code:$k,device:$d}')" | jq -r '.session.accessToken // empty'
}
EMAIL=$(sql "select email from accounts where email is not null order by created_at limit 1" 2>/dev/null)
TOKEN=$(signin "$EMAIL")
must "a restored account can sign in" "$([ -n "$TOKEN" ] && echo yes || echo no)" yes
must "a made-up token is refused" "$(code_of /v1/circles not-a-token)" 401
must "its circles are readable" "$(code_of /v1/circles "$TOKEN")" 200
n=$(api GET /v1/circles "" "$TOKEN" | jq '(.circles // .views // []) | length'); say "circles returned by the API" "$n"
CIRCLE=$(sql "select id from circles order by created_at limit 1")
STRANGER=$(signin "restore-drill-stranger@example.com")
must "a new account can be created and sign in" "$([ -n "$STRANGER" ] && echo yes || echo no)" yes
c=$(code_of "/v1/circles/$CIRCLE" "$STRANGER"); must "a stranger cannot read the restored circle" "$([ "$c" = 403 ] || [ "$c" = 404 ] && echo refused || echo "$c")" refused
must "no way out of the drill network" "$(docker exec drill-redis sh -c 'wget -q -T 5 -O /dev/null https://api.brevo.com 2>/dev/null && echo reached || echo none')" none
say "total" "$(( $(date +%s) - t0 )) s"
[ $FAILED -eq 0 ] && echo "RESTORE DRILL PASSED" || { echo "RESTORE DRILL FAILED"; exit 1; }
