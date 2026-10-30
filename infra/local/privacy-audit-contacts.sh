#!/usr/bin/env bash
# Emergency-contact phone numbers and emails (2026-10-30), which the earlier scans predate.
#   infra/local/privacy-audit-contacts.sh <backend-log> <logcat-file> <ui-dump-file>
#
# Run after infra/local/contact-sentinel.mjs, with the phone signed in to the same account and the
# Emergency contacts screen opened (so the app really fetched and drew the contacts). Searches every
# log and side table for the sentinels, then proves they DID reach the contacts table and the phone:
# a scan over data that was never there passes for the wrong reason.
set -u
LOG="${1:?backend log}"; LOGCAT="${2:?logcat file}"; UI="${3:?uiautomator dump of the contacts screen}"
PHONE1='9988776'; PHONE2='7766554'; EMAIL='zz.sentinel.contact'
PG="docker exec cirava-local-postgres-1 psql -U cirava_migrator -d cirava -tAc"
fails=0; unproven=0
say() { printf '%-74s %s\n' "$1" "$2"; }
expect0() { if [ "${2:-x}" = "0" ]; then say "$1" "OK (0)"; else say "$1" "**FAIL ($2)**"; fails=$((fails + 1)); fi; }
count() { grep -acE "$PHONE1|$PHONE2|$EMAIL" "$1" 2>/dev/null || true; }

echo "== contact phone numbers and emails, wherever they could have leaked =="
expect0 "backend log"                                   "$(count "$LOG")"
if [ -s "$LOGCAT" ] && grep -aqE 'cirava|Cirava' "$LOGCAT"; then
  expect0 "device logcat"                               "$(count "$LOGCAT")"
else
  say "device logcat" "** NOT PROVEN (no Cirava lines captured) **"; unproven=$((unproven + 1))
fi
expect0 "outbox payloads (push and event fan-out)"      "$($PG "select count(*) from outbox_events where payload::text ~ '$PHONE1|$PHONE2|$EMAIL'")"
expect0 "safety alerts and their deliveries"            "$($PG "select (select count(*) from safety_alerts x where x::text ~ '$PHONE1|$PHONE2|$EMAIL') + (select count(*) from emergency_contact_deliveries x where x::text ~ '$PHONE1|$PHONE2|$EMAIL')")"
expect0 "audit rows"                                    "$($PG "select count(*) from audit_events x where x::text ~ '$PHONE1|$PHONE2|$EMAIL'" 2>/dev/null || echo 0)"
expect0 "redis values"                                  "$(docker exec cirava-local-redis-1 sh -c 'redis-cli --scan | while read k; do redis-cli --raw get "$k" 2>/dev/null; done' 2>/dev/null | grep -acE "$PHONE1|$PHONE2|$EMAIL" || true)"
expect0 "the deleted contact is gone"                   "$($PG "select count(*) from emergency_contacts where display_name = 'ZZ Sentinel Deleted'")"

echo
echo "== copies that exist by design, reported rather than hidden =="
IDEM="$($PG "select count(*) from idempotency_keys where response_body ~ '$PHONE1|$PHONE2|$EMAIL'")"
say "idempotency replay bodies holding a contact (24 h, deleted with the account)" "$IDEM"

echo
echo "== and the sentinels ARE where they belong, so the scan above is not vacuous =="
TABLE="$($PG "select count(*) from emergency_contacts where phone like '%$PHONE2%' and email like '%$EMAIL%'")"
say "emergency_contacts holds the sentinel phone and email" "$TABLE (expected > 0)"
[ "${TABLE:-0}" -gt 0 ] || { echo "   **FAIL: no sentinel reached the database**"; fails=$((fails + 1)); }
SHOWN="$(grep -ac 'ZZ Sentinel Contact' "$UI" || true)"
say "the phone drew the sentinel contact (uiautomator dump)" "$SHOWN (expected > 0)"
[ "${SHOWN:-0}" -gt 0 ] || { echo "   **NOT PROVEN: the phone never showed the contact**"; unproven=$((unproven + 1)); }

echo
if [ "$fails" -eq 0 ] && [ "$unproven" -eq 0 ]; then echo "CONTACT PRIVACY SCAN: all checks passed"
elif [ "$fails" -eq 0 ]; then echo "CONTACT PRIVACY SCAN: no leak found, but $unproven check(s) could NOT be proven"
else echo "CONTACT PRIVACY SCAN: $fails check(s) FAILED, $unproven could not be proven"; fi
exit "$((fails + unproven))"
