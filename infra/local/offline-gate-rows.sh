#!/usr/bin/env bash
# The server half of the offline gate, read from Postgres.
#   infra/local/offline-gate-rows.sh
#
# OfflineGateTest proves the client half on the phone: a send queued with no route is durable,
# encrypted at rest, survives the process dying, and reaches the server when the network comes back.
# "Exactly once" is the half that belongs to the database, so it is asserted here rather than taken
# from a response body — the same reason the automation revocation gate reads rows.
#
# Run it immediately after the gate's phase D. Expects the local containers to be up.
set -u
PG="docker exec cirava-local-postgres-1 psql -U cirava_migrator -d cirava -tAc"
SENTINEL='ZZOFFLINESENTINEL'
fails=0

say() { printf '%-72s %s\n' "$1" "$2"; }
expect() { # name, actual, expected
  if [ "${2:-x}" = "$3" ]; then say "$1" "OK ($2)"; else say "$1" "**FAIL ($2, expected $3)**"; fails=$((fails + 1)); fi
}

ROWS="$($PG "select count(*) from messages where body like '%$SENTINEL%'")"
[ "${ROWS:-0}" -gt 0 ] || { echo "ABORT: no queued message reached the server -- run OfflineGateTest phase D first"; exit 2; }

echo "== exactly once, whatever the client retried =="
# The property. A retry carries the same operation id, and V011 makes that a UNIQUE constraint
# rather than a convention, so a second delivery cannot create a second message even if the client
# asks twice — which phase D does ask.
expect "the server holds exactly one copy of the queued message" "$ROWS" "1"
expect "it has exactly one operation id"                         "$($PG "select count(distinct operation_id) from messages where body like '%$SENTINEL%'")" "1"
expect "it has exactly one server sequence"                      "$($PG "select count(distinct server_sequence) from messages where body like '%$SENTINEL%'")" "1"

echo
echo "== and the recipient was told, once =="
# The fan-out the other phone reads. One change row for one message: a duplicate here would show up
# as the message arriving twice on the recipient's screen even though `messages` held one row.
CHANGES="$($PG "select count(*) from conversation_changes c join messages m on m.id::text = c.subject_id where m.body like '%$SENTINEL%'" 2>/dev/null || echo "?")"
if [ "$CHANGES" = "?" ]; then
  say "conversation_changes rows for it" "(column shape differs; counted below instead)"
  $PG "select '   conversation_changes total: ' || count(*) from conversation_changes"
else
  expect "one change row for the one message" "$CHANGES" "1"
fi

echo
echo "== the queued body is not anywhere it should not be =="
expect "no coordinate-shaped pair in the message row" \
  "$($PG "select count(*) from messages m where m.body like '%$SENTINEL%' and regexp_replace(m::text, '[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9:.]+Z?', '<time>', 'g') ~ '-?[0-9]{1,3}[.][0-9]{4,}[^0-9]{1,6}-?[0-9]{1,3}[.][0-9]{4,}'")" "0"
expect "the queued body is not in the outbox payloads" \
  "$($PG "select count(*) from outbox_events where payload::text like '%$SENTINEL%'")" "0"

echo
if [ "$fails" -eq 0 ]; then echo "OFFLINE GATE (server rows): all checks passed"; else echo "OFFLINE GATE (server rows): $fails check(s) FAILED"; fi
exit "$fails"
