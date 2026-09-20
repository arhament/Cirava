#!/usr/bin/env bash
# Phase 12 privacy audit (docs/adr/0038, plan §107): where may a coordinate, a token or a
# person's content appear, and does it? Run against the local stack after a device run.
#   infra/local/privacy-audit.sh <backend-log> <logcat-file>
# A coordinate pattern is two decimals with 4+ fraction digits near each other; timestamps
# also match, so every hit is printed for a person to read — the script counts, a person judges.
set -u
LOG="${1:?backend log}"; LOGCAT="${2:?logcat file}"
COORD='-?[0-9]{1,3}\.[0-9]{4,}[^0-9]{1,6}-?[0-9]{1,3}\.[0-9]{4,}'
TOKEN='(Bearer [A-Za-z0-9_-]{20,}|refreshToken|accessToken|ya29\.|xkeysib-|device-test-token)'
echo "== backend log: coordinate-shaped pairs"; grep -cE -- "$COORD" "$LOG"; grep -oE -- "$COORD" "$LOG" | head -5
echo "== backend log: token-shaped values"; grep -cE "$TOKEN" "$LOG"
echo "== app logcat (com.cirava lines only): coordinate-shaped pairs"; grep -E "cirava|Cirava" "$LOGCAT" | grep -cE -- "$COORD"; grep -E "cirava|Cirava" "$LOGCAT" | grep -oE -- "$COORD" | head -5
echo "== app logcat (com.cirava lines only): token-shaped values"; grep -E "cirava|Cirava" "$LOGCAT" | grep -cE "$TOKEN"
echo "== redis keys (only rate-limit and challenge prefixes are expected; no coordinates)"
docker exec cirava-local-redis-1 redis-cli --scan 2>/dev/null | sed -E 's/:[^:]*$//' | sort | uniq -c
echo "== outbox payloads with a coordinate-shaped pair"
docker exec cirava-local-postgres-1 psql -U cirava_migrator -d cirava -tAc "select count(*) from outbox_events where payload::text ~ '$COORD'"
echo "== audit tables with a coordinate column"
docker exec cirava-local-postgres-1 psql -U cirava_migrator -d cirava -tAc "select table_name||'.'||column_name from information_schema.columns where table_name in ('audit_events','location_audit','circle_events') and (column_name ilike '%lat%' or column_name ilike '%lon%' or column_name ilike '%point%')"
echo "== tables that hold a coordinate (expected: latest_locations, location_history only)"
docker exec cirava-local-postgres-1 psql -U cirava_migrator -d cirava -tAc "select distinct table_name from information_schema.columns where udt_name='geography'"
echo "== location_history rows and oldest age"
docker exec cirava-local-postgres-1 psql -U cirava_migrator -d cirava -tAc "select count(*), coalesce(extract(epoch from (now()-min(captured_at)))/3600,0)::int||' h' from location_history"
