#!/usr/bin/env bash
# What automation, driving and activity added, which the Phase 12 and Phase 16 audits predate:
# automation rules (a rule's action carries text somebody wrote), execution records, driving
# summaries and the activity reading on a location.
#   infra/local/privacy-audit-automation.sh <backend-log> <backend-err> <logcat-file>
#
# Run it after automation-validation.mjs and a device run. Every rule that script creates carries
# the sentinel ZZAUTOSENTINEL in its action text, so a hit here is exact rather than heuristic --
# and the scan also asserts the sentinel DID reach automations.definition, because a privacy scan
# over an empty database passes for the wrong reason.
set -u
LOG="${1:?backend log}"; ERR="${2:?backend err}"; LOGCAT="${3:?logcat file}"
SENTINEL='ZZAUTOSENTINEL'
PG="docker exec cirava-local-postgres-1 psql -U cirava_migrator -d cirava -tAc"
fails=0

say() { printf '%-72s %s\n' "$1" "$2"; }
expect0() { # name, count
  if [ "${2:-x}" = "0" ]; then say "$1" "OK (0)"; else say "$1" "**FAIL ($2)**"; fails=$((fails + 1)); fi
}
# A check that could not be run is not a check that passed. Counted separately and reported, so a
# missing device capture cannot be mistaken for a clean device.
unproven=0
notproven() { say "$1" "** NOT PROVEN **"; unproven=$((unproven + 1)); }

# A scan over a capture that holds nothing from this app proves nothing about the app. Checked
# first, because an empty file makes every logcat line below read as a pass.
DEVICE_LINES=0
[ -s "$LOGCAT" ] && DEVICE_LINES="$(grep -acE "cirava|Cirava" "$LOGCAT" || true)"

echo "== a rule's own words, wherever they could have leaked =="
expect0 "backend log (stdout)"                       "$(grep -c "$SENTINEL" "$LOG" || true)"
expect0 "backend log (stderr)"                       "$(grep -c "$SENTINEL" "$ERR" || true)"
if [ "${DEVICE_LINES:-0}" -gt 0 ]; then
  expect0 "device logcat ($DEVICE_LINES Cirava lines)"  "$(grep -ac "$SENTINEL" "$LOGCAT" || true)"
else
  notproven "device logcat -- no Cirava lines in the capture"
fi
expect0 "outbox payloads"                            "$($PG "select count(*) from outbox_events where payload::text like '%$SENTINEL%'")"
# The execution record is the history screen's source. It must say what happened and never what the
# rule would have said: "Cirava announced <text>" in a history row is the rule's content kept twice.
expect0 "automation_executions (the history rows)"   "$($PG "select count(*) from automation_executions x where x::text like '%$SENTINEL%'")"
expect0 "redis values"                               "$(docker exec cirava-local-redis-1 sh -c 'redis-cli --scan | while read k; do redis-cli --raw get "$k" 2>/dev/null; redis-cli --raw lrange "$k" 0 -1 2>/dev/null; done' 2>/dev/null | grep -c "$SENTINEL" || true)"
expect0 "any audit table"                            "$($PG "select count(*) from audit_events x where x::text like '%$SENTINEL%'" 2>/dev/null || echo 0)"
expect0 "circle_events (the circle's own history)"   "$($PG "select count(*) from circle_events x where x::text like '%$SENTINEL%'" 2>/dev/null || echo 0)"

echo
echo "== and it IS where it is supposed to be, so the scan above is not vacuous =="
RULES="$($PG "select count(*) from automations where definition::text like '%$SENTINEL%'")"
EXECUTED="$($PG "select count(*) from automation_executions where outcome = 'Executed'")"
say "automations.definition holds the sentinel rules"   "$RULES (expected > 0)"
say "automation_executions has a run that happened"     "$EXECUTED (expected > 0)"
[ "${RULES:-0}" -gt 0 ] || { echo "   **FAIL: the scan proved nothing — no sentinel rule reached the database**"; fails=$((fails + 1)); }
# A scan over a subsystem that never ran is the Phase 17 version of the same mistake: before
# Checkpoint H nothing fed the engine, so there were no executions to audit at all and every check
# above would have passed while the feature did not exist.
[ "${EXECUTED:-0}" -gt 0 ] || { echo "   **FAIL: no rule ever ran, so the execution checks proved nothing**"; fails=$((fails + 1)); }

echo
echo "== no coordinate anywhere automation, driving or activity can reach =="
COORD='-?[0-9]{1,3}\.[0-9]{4,}[^0-9]{1,6}-?[0-9]{1,3}\.[0-9]{4,}'
for t in automations automation_executions automation_rate_limits driving_summaries; do
  n="$($PG "select count(*) from information_schema.columns where table_name='$t' and (column_name ilike '%lat%' or column_name ilike '%lon%' or column_name ilike '%point%' or column_name ilike '%coord%' or udt_name='geography')" 2>/dev/null || echo 0)"
  expect0 "$t has no coordinate column" "$n"
done
# A place in a rule travels as an id precisely so that a routine cannot be reconstructed from a
# fact stream (ADR 0046). A coordinate in a rule's definition would undo that on its own.
expect0 "a coordinate inside a rule definition"      "$($PG "select count(*) from automations where definition::text ~ '$COORD'")"
expect0 "a coordinate inside an execution record"    "$($PG "select count(*) from automation_executions x where x::text ~ '$COORD'")"
expect0 "a coordinate in a driving summary"          "$($PG "select count(*) from driving_summaries x where x::text ~ '$COORD'" 2>/dev/null || echo 0)"

echo
echo "== the activity reading is an enum name, never free text or a speed trace =="
BAD="$($PG "select count(*) from latest_locations where activity is not null and activity not in ('Driving','Walking','Cycling','Stationary','Unknown')")"
expect0 "latest_locations.activity holds only known kinds" "$BAD"
# V014's own CHECK, restated here because a privacy property enforced only by a migration is one
# nobody re-reads: all three activity columns are present together or not at all.
expect0 "a half-written activity reading"            "$($PG "select count(*) from latest_locations where num_nulls(activity, activity_certainty, activity_at) not in (0,3)")"
expect0 "a confident cycling reading (never claimed)" "$($PG "select count(*) from latest_locations where activity = 'Cycling' and activity_certainty = 'High'")"

echo
echo "== what the log DOES say about a rule, so it is auditable without being readable =="
$PG "select coalesce(string_agg(outcome || '=' || n, ' '), '(none)') from (select outcome, count(*) n from automation_executions group by outcome) s" | sed 's/^/   outcomes: /'
grep -o '"message":"http \(POST\|GET\|DELETE\) /v1/automations[^"]*"' "$LOG" | sort | uniq -c | head -5
echo "   (an id and a verb; the rule's words appear in none of them)"
echo
if [ "$fails" -eq 0 ] && [ "$unproven" -eq 0 ]; then
  echo "PHASE 17 PRIVACY SCAN: all checks passed"
elif [ "$fails" -eq 0 ]; then
  echo "PHASE 17 PRIVACY SCAN: no leak found, but $unproven check(s) could NOT be proven -- capture the device log and run it again"
else
  echo "PHASE 17 PRIVACY SCAN: $fails check(s) FAILED, $unproven could not be proven"
fi
exit "$((fails + unproven))"
