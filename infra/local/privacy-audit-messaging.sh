#!/usr/bin/env bash
# What messaging and the safety gateway added, which infra/local/privacy-audit.sh predates:
# message bodies, safety notes, the change log and the conversation tables.
#   infra/local/privacy-audit-messaging.sh <backend-log> <backend-err> <logcat-file>
#
# Run it after two-account-validation.mjs and a device run. Every body and note that script
# writes carries the sentinel ZZSENTINEL, so a hit here is exact rather than heuristic -- and
# the scan also asserts the sentinel DID reach messages.body and safety_sessions.note, because
# a privacy scan over an empty database passes for the wrong reason.
set -u
LOG="${1:?backend log}"; ERR="${2:?backend err}"; LOGCAT="${3:?logcat file}"
SENTINEL='ZZSENTINEL'
PG="docker exec cirava-local-postgres-1 psql -U cirava_migrator -d cirava -tAc"
fails=0

say() { printf '%-72s %s\n' "$1" "$2"; }
expect0() { # name, count
  if [ "${2:-x}" = "0" ]; then say "$1" "OK (0)"; else say "$1" "**FAIL ($2)**"; fails=$((fails + 1)); fi
}
# A check that could not be run is not a check that passed, and it is not a leak either. An empty
# logcat capture makes `grep -ac` return nothing, which `expect0` read as a count it could not
# recognise and reported as a **FAIL** — so a missing device log looked exactly like the sentinel
# having been found on the device. Counted separately, so the distinction is legible.
unproven=0
notproven() { say "$1" "** NOT PROVEN **"; unproven=$((unproven + 1)); }
DEVICE_LINES=0
[ -s "$LOGCAT" ] && DEVICE_LINES="$(grep -acE 'cirava|Cirava' "$LOGCAT" || true)"
if_device() { # name, already-evaluated count
  if [ "${DEVICE_LINES:-0}" -gt 0 ]; then expect0 "$1" "$2"; else notproven "$1 -- no Cirava lines in the capture"; fi
}

echo "== a message body or a safety note, wherever it could have leaked =="
expect0 "backend log (stdout)"                      "$(grep -c "$SENTINEL" "$LOG" || true)"
expect0 "backend log (stderr)"                      "$(grep -c "$SENTINEL" "$ERR" || true)"
if_device "device logcat"                             "$(grep -ac "$SENTINEL" "$LOGCAT" || true)"
expect0 "outbox payloads"                           "$($PG "select count(*) from outbox_events where payload::text like '%$SENTINEL%'")"
expect0 "conversation_changes (the sync spine)"     "$($PG "select count(*) from conversation_changes c where c::text like '%$SENTINEL%'")"
expect0 "redis values"                              "$(docker exec cirava-local-redis-1 sh -c 'redis-cli --scan | while read k; do redis-cli --raw get "$k" 2>/dev/null; redis-cli --raw lrange "$k" 0 -1 2>/dev/null; done' 2>/dev/null | grep -c "$SENTINEL" || true)"
expect0 "any audit table"                           "$($PG "select count(*) from audit_events x where x::text like '%$SENTINEL%'" 2>/dev/null || echo 0)"

echo
echo "== and it IS where it is supposed to be, so the scan above is not vacuous =="
BODIES="$($PG "select count(*) from messages where body like '%$SENTINEL%'")"
NOTES="$($PG "select count(*) from safety_sessions where note like '%$SENTINEL%'")"
say "messages.body holds the sentinel bodies"  "$BODIES (expected > 0)"
say "safety_sessions.note holds the sentinel note" "$NOTES (expected > 0)"
[ "${BODIES:-0}" -gt 0 ] || { echo "   **FAIL: the scan proved nothing — no sentinel reached the database**"; fails=$((fails + 1)); }
[ "${NOTES:-0}" -gt 0 ] || { echo "   **FAIL: the scan proved nothing — no safety note reached the database**"; fails=$((fails + 1)); }

echo
echo "== tokens, codes and credentials =="
TOKEN='(Bearer [A-Za-z0-9_-]{20,}|refreshToken|accessToken|ya29\.|xkeysib-)'
expect0 "token-shaped values in the backend log"    "$(grep -cE "$TOKEN" "$LOG" || true)"
expect0 "token-shaped values in stderr"             "$(grep -cE "$TOKEN" "$ERR" || true)"
if_device "token-shaped values in logcat (cirava)"    "$(grep -aE 'cirava|Cirava' "$LOGCAT" | grep -cE "$TOKEN" || true)"
# A sign-in code is six digits. `code=123456` is what a careless log line looks like, but MIUI's own
# launcher spam prints `mHashCode=155062186` and `hashCode : 40812603` on lines that mention Cirava
# by intent component, so "code" must not be preceded by a letter — otherwise every device run
# "fails" this check on somebody else's logging. A count, never the lines: printing them would put
# the very thing being looked for into this output.
CODE='(^|[^A-Za-z])code["'"'"'=: ]+[0-9]{6}'
expect0 "a labelled sign-in code in the backend log" "$(grep -cEi "$CODE" "$LOG" || true)"
if_device "a labelled sign-in code in logcat"          "$(grep -acEi "$CODE" "$LOGCAT" || true)"
expect0 "email_challenges keeps a plaintext code"    "$($PG "select count(*) from information_schema.columns where table_name='email_challenges' and column_name in ('code','plaintext_code')")"
expect0 "the Brevo API key anywhere in a log"        "$(grep -c 'xkeysib-' "$LOG" "$ERR" 2>/dev/null | awk -F: '{s+=$2} END{print s+0}')"
expect0 "a real Brevo send happened"                 "$(grep -c 'email.brevo' "$LOG" || true)"

echo
echo "== a coordinate on the safety or messaging wire =="
COORD='-?[0-9]{1,3}\.[0-9]{4,}[^0-9]{1,6}-?[0-9]{1,3}\.[0-9]{4,}'
for t in safety_sessions safety_alerts safety_acknowledgements safety_deliveries conversations conversation_members messages message_reactions message_deliveries conversation_changes; do
  n="$($PG "select count(*) from information_schema.columns where table_name='$t' and (column_name ilike '%lat%' or column_name ilike '%lon%' or column_name ilike '%point%' or column_name ilike '%coord%' or udt_name='geography')")"
  expect0 "$t has no coordinate column" "$n"
done
expect0 "coordinate-shaped pairs in the backend log" "$(grep -cE -- "$COORD" "$LOG" || true)"

echo
echo "== what the log DOES say about a message, so it is auditable without being readable =="
$PG "select count(*) from conversation_changes" | sed 's/^/   conversation_changes rows: /'
grep -o '"message":"http POST /v1/conversations/[^"]*"' "$LOG" | sort | uniq -c | head -5
echo
if [ "$fails" -eq 0 ] && [ "$unproven" -eq 0 ]; then
  echo "PHASE 16 PRIVACY SCAN: all checks passed"
elif [ "$fails" -eq 0 ]; then
  echo "PHASE 16 PRIVACY SCAN: no leak found, but $unproven check(s) could NOT be proven -- capture the device log and run it again"
else
  echo "PHASE 16 PRIVACY SCAN: $fails check(s) FAILED, $unproven could not be proven"
fi
exit "$((fails + unproven))"
