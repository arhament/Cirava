#!/usr/bin/env bash
# The one property the automation subsystem exists to guarantee, checked against the **rows**.
#   infra/local/automation-revocation-gate.sh
#
# `automation-validation.mjs` already proves this over HTTP, and that is the right level for most of
# it: a person's rule list and execution history are what they actually see. But an API can agree
# with itself. This reads Postgres directly, so "the rule is disabled" and "nothing else ran" are
# statements about persisted state rather than about a response body.
#
# Run it immediately after automation-validation.mjs, which leaves its rules and executions behind on
# purpose. Expects the LAN backend and the local containers to be up.
set -u
PG="docker exec cirava-local-postgres-1 psql -U cirava_migrator -d cirava -tAc"
fails=0

say() { printf '%-72s %s\n' "$1" "$2"; }
ok()  { say "$1" "OK ($2)"; }
bad() { say "$1" "**FAIL ($2)**"; fails=$((fails + 1)); }
expect() { # name, actual, expected
  if [ "${2:-x}" = "$3" ]; then ok "$1" "$2"; else bad "$1 (expected $3)" "$2"; fi
}

# The validation script's circle rule: the one that announces, owned by the member who then leaves.
# Identified by its action rather than by an id, so this script needs nothing passed to it.
RULE="$($PG "select id from automations where definition::text like '%ZZAUTOSENTINEL%' and circle_id is not null order by created_at desc limit 1")"
[ -n "$RULE" ] || { echo "ABORT: no sentinel circle rule in the database -- run automation-validation.mjs first"; exit 2; }
echo "rule under test: $RULE"
echo

echo "== the rule itself =="
# Disabled rather than deleted (ADR 0046 §53): somebody who comes back finds it where they left it.
expect "the row still exists"                       "$($PG "select count(*) from automations where id = '$RULE'")" "1"
expect "enabled is false after the owner left"      "$($PG "select enabled from automations where id = '$RULE'")" "f"
expect "it still belongs to its circle"             "$($PG "select count(*) from automations where id = '$RULE' and circle_id is not null")" "1"
# The version is what the execution key is partly made of. Disabling must not bump it, or the rule's
# own history would detach from it.
expect "disabling did not bump the version"         "$($PG "select version from automations where id = '$RULE'")" "1"

echo
echo "== what it did, and did not do =="
# Exactly one authorized run. This is the assertion that fails if a rule acts after its permission
# has gone, and the one that fails the other way — zero — if nothing ever fed the engine.
expect "exactly one Executed row"                   "$($PG "select count(*) from automation_executions where automation_id = '$RULE' and outcome = 'Executed'")" "1"
expect "no Executed row after the rule was disabled" "$($PG "select count(*) from automation_executions e join automations a on a.id = e.automation_id where e.automation_id = '$RULE' and e.outcome = 'Executed' and e.at > a.updated_at")" "0"
# The owner's own membership is gone: the row is the revocation, not a flag somewhere else.
expect "the owner is no longer an active member"     "$($PG "select count(*) from memberships m join automations a on a.circle_id = m.circle_id and a.owner = m.account_id where a.id = '$RULE' and m.state = 'Active'")" "0"

echo
echo "== the execution key is a constraint, not a convention =="
# (automation_id, version, fact_id) is the primary key. A duplicate insert is impossible rather than
# merely unlikely, and this proves the key is the one that is actually enforced.
DUP="$($PG "insert into automation_executions (automation_id, version, fact_id, outcome, chain_id, depth, at) select automation_id, version, fact_id, outcome, chain_id, depth, at from automation_executions where automation_id = '$RULE' limit 1" 2>&1 | grep -c "duplicate key\|violates unique" || true)"
expect "re-inserting one execution row is refused by the database" "$DUP" "1"

echo
echo "== the stored rule carries no coordinate =="
# A **pair** of decimals near each other, which is the project's definition of coordinate-shaped, and
# with ISO timestamps removed first. A single decimal matches the fractional seconds in
# "2026-10-04T06:41:36.661980800Z" — the first version of this check reported that as a coordinate,
# which is how a privacy scan teaches people to ignore it.
COORD='-?[0-9]{1,3}[.][0-9]{4,}[^0-9]{1,6}-?[0-9]{1,3}[.][0-9]{4,}'
expect "no coordinate-shaped pair in the definition" \
  "$($PG "select count(*) from automations where id = '$RULE' and regexp_replace(definition::text, '[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9:.]+Z?', '<time>', 'g') ~ '$COORD'")" "0"
expect "no coordinate-shaped pair in its execution rows" \
  "$($PG "select count(*) from automation_executions x where x.automation_id = '$RULE' and regexp_replace(x::text, '[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9:.]+Z?', '<time>', 'g') ~ '$COORD'")" "0"

echo
echo "== and the history a person can still read =="
$PG "select 'outcomes: ' || coalesce(string_agg(outcome || '=' || n, ' '), '(none)') from (select outcome, count(*) n from automation_executions where automation_id = '$RULE' group by outcome) s" | sed 's/^/   /'

echo
if [ "$fails" -eq 0 ]; then echo "AUTOMATION REVOCATION GATE: all row checks passed"; else echo "AUTOMATION REVOCATION GATE: $fails check(s) FAILED"; fi
exit "$fails"
