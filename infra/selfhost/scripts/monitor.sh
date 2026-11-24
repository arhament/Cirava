#!/bin/bash
# Free monitoring with email alerts (2026-11-24). No service to sign up for: it runs from cron and sends
# through the Brevo account the server already uses, to CIRAVA_ALERT_EMAIL (else CIRAVA_ACME_EMAIL) in .env.
#
#   monitor.sh server     on the live machine, every 5 minutes: containers, health, database, Redis, TURN,
#                         disk, memory, backups, uploads, certificate, backend errors, restart pending
#   monitor.sh outside    on another machine (the standby): is the public address answering, and its TLS.
#                         The only one that can report the live machine being down.
#   monitor.sh test       sends one test alert and says whether Brevo accepted it
#   ... --dry-run         prints what it found, sends nothing, changes no state
#
# An email goes out when a check has failed twice running (so a restart does not page anyone), again once a
# day while it stays failed, and once when it recovers. Never more than 12 a day: Brevo's 300 free messages
# also carry sign-in codes. Emails hold check names and numbers only, no account or location data.
set -u
export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
cd "$(dirname "$0")/.."
MODE=${1:-server}; DRY=${2:-}
STATE=${MONITOR_STATE:-/var/lib/cirava-monitor}; mkdir -p "$STATE" && chmod 700 "$STATE"
env_of() { cat .env.host .env 2>/dev/null | sed -n "s/^$1=//p" | head -n 1 | sed 's/^"\(.*\)"$/\1/'; }
DOMAIN=${MONITOR_DOMAIN:-$(env_of CIRAVA_DOMAIN)}
HOST=$(hostname)
FAILS=(); OKS=()
ok() { OKS+=("$1"); }
bad() { FAILS+=("$1|$2"); }
# check <name> <what to say when it is wrong> <command...>
check() { local name=$1 say=$2; shift 2; if "$@" >/dev/null 2>&1; then ok "$name"; else bad "$name" "$say"; fi; }

send() {  # subject, body; 0 when Brevo accepted it
  local to key from day count code
  to=$(env_of CIRAVA_ALERT_EMAIL); [ -n "$to" ] || to=$(env_of CIRAVA_ACME_EMAIL)
  key=$(env_of CIRAVA_EMAIL_API_KEY); from=$(env_of CIRAVA_EMAIL_FROM_ADDRESS)
  [ -n "$to" ] && [ -n "$key" ] && [ -n "$from" ] || { echo "alert email is not configured" >&2; return 1; }
  day=$STATE/sent-$(date -u +%Y%m%d); count=$(cat "$day" 2>/dev/null || echo 0)
  [ "$count" -lt 12 ] || { echo "daily alert limit reached; not sent: $1" >&2; return 1; }
  # The key goes in on standard input so it is never in the process list.
  code=$(printf 'header = "api-key: %s"\n' "$key" | curl -sS -K - -m 20 -o "$STATE/last-send.json" -w '%{http_code}' \
    -H 'Content-Type: application/json' https://api.brevo.com/v3/smtp/email \
    -d "$(jq -n --arg to "$to" --arg from "$from" --arg s "$1" --arg b "$2" \
      '{sender:{name:"Cirava monitor",email:$from},to:[{email:$to}],subject:$s,textContent:$b}')")
  echo $((count + 1)) > "$day"
  [ "$code" = 201 ] || { echo "Brevo answered $code" >&2; return 1; }
}

code_of() { curl -s -m 20 -o /dev/null -w '%{http_code}' --resolve "$DOMAIN:443:$1" "https://$DOMAIN$2"; }

public_checks() {
  # The public address, the way a phone reaches it: a public resolver, not this machine's tailnet one.
  local ip body end days p
  ip=$(dig +short +time=5 +tries=2 A "$DOMAIN" @1.1.1.1 | grep -E '^[0-9.]+$' | head -n 1)
  [ -n "$ip" ] || ip=$(dig +short +time=5 +tries=2 A "$DOMAIN" @8.8.8.8 | grep -E '^[0-9.]+$' | head -n 1)
  if [ -z "$ip" ]; then bad dns "the name $DOMAIN does not resolve publicly"; return; fi
  ok dns
  body=$(curl -s -m 25 --resolve "$DOMAIN:443:$ip" "https://$DOMAIN/health/ready")
  check public-health "https://$DOMAIN/health/ready is not answering ok from outside" test "$(jq -r .status <<<"$body" 2>/dev/null)" = ok
  for p in /privacy /account-deletion /.well-known/assetlinks.json; do
    check "page$p" "https://$DOMAIN$p is not answering 200" test "$(code_of "$ip" "$p")" = 200
  done
  end=$(echo | timeout 20 openssl s_client -connect "$ip:443" -servername "$DOMAIN" 2>/dev/null | openssl x509 -noout -enddate 2>/dev/null | cut -d= -f2)
  if [ -z "$end" ]; then bad certificate "could not read the HTTPS certificate"; return; fi
  days=$(( ($(date -d "$end" +%s) - $(date +%s)) / 86400 ))
  check certificate "the HTTPS certificate has $days days left" test "$days" -ge 14
}

hours_since() { echo $(( ($(date -u +%s) - $(cat "$1" 2>/dev/null || echo 0)) / 3600 )); }
backend_lines() { docker logs --since "$1" cirava-backend-1 2>&1 | grep -vE 'exceptionCaught\(\)' | grep -cE "$2"; }

server_checks() {
  local s state n body
  for s in db redis backend caddy turn backup; do
    state=$(docker inspect "cirava-$s-1" --format '{{.State.Status}}' 2>/dev/null)
    check "container-$s" "container $s is ${state:-missing}" test "$state" = running
    n=$(docker inspect "cirava-$s-1" --format '{{.RestartCount}}' 2>/dev/null)
    check "restarts-$s" "container $s has restarted ${n:-?} times" test "${n:-99}" -lt 5
  done
  body=$(curl -s -m 10 http://127.0.0.1:8081/health/ready)
  check database "the backend cannot use the database" test "$(jq -r .components.database <<<"$body" 2>/dev/null)" = ok
  check redis "the backend cannot use Redis" test "$(jq -r .components.redis <<<"$body" 2>/dev/null)" = ok
  check postgres "PostgreSQL is not accepting connections" docker exec cirava-db-1 pg_isready -q -U cirava_migrator -d cirava
  n=$(docker exec cirava-db-1 psql -U cirava_migrator -d cirava -tAc "select count(*) from outbox_events where (status = 'pending' and available_at < now() - interval '15 minutes') or (status = 'failed' and created_at > now() - interval '1 day')" 2>/dev/null)
  check outbox "${n:-an unknown number of} events are stuck or failed on their way to people" test "${n:-99}" -eq 0
  check turn-port "nothing is listening on the TURN port 3478/udp" bash -c "ss -lnuH 'sport = :3478' | grep -q ."
  check funnel "Tailscale Funnel is not publishing the server" bash -c "tailscale funnel status 2>/dev/null | grep -q 8081"

  n=$(df --output=pcent / | tail -n 1 | tr -dc 0-9); check disk "the disk is $n% full" test "$n" -lt 85
  n=$(df --output=ipcent / | tail -n 1 | tr -dc 0-9); check inodes "$n% of the disk's inodes are used" test "$n" -lt 85
  n=$(awk '/MemAvailable/{a=$2}/MemTotal/{t=$2}END{print int(100*a/t)}' /proc/meminfo); check memory "only $n% of memory is available" test "$n" -ge 10
  n=$(awk '{print int($1*100)}' /proc/loadavg); check load "the load average is $(cut -d' ' -f1 /proc/loadavg)" test "$n" -lt $(( $(nproc) * 300 ))

  n=$(hours_since backups/.last-success); check backup "the last good database backup is $n hours old" test "$n" -lt 27
  n=$(hours_since backups/.last-upload); check backup-upload "the last off-machine backup copy is $n hours old" test "$n" -lt 33
  n=$(find backups -name '*.invalid' | wc -l); check backup-files "$n unreadable dump(s) were set aside in backups/" test "$n" -eq 0

  # A burst in the last 15 minutes, not a single line. A phone dropping its socket is logged at ERROR by the
  # HTTP engine ("exceptionCaught()") and is not a fault; backend_lines leaves it out.
  n=$(backend_lines 15m '"level":"ERROR"'); check backend-errors "$n backend errors in 15 minutes" test "$n" -lt 20
  n=$(backend_lines 60m 'push\.fanout .*failed=true'); check push-errors "$n notification sends failed in an hour" test "$n" -lt 5
  n=$(backend_lines 60m 'email\.brevo status=[45]'); check email-errors "$n sign-in emails were refused by Brevo in an hour" test "$n" -lt 3
  n=0; [ -f /var/run/reboot-required ] && n=$(( ($(date +%s) - $(stat -c %Y /var/run/reboot-required)) / 86400 ))
  check reboot "security updates have waited $n days for a restart" test "$n" -lt 14
}

case "$MODE" in
  test) send "[Cirava] Test alert from $HOST" "This is a test. Alerts about the Cirava server will arrive like this one." && echo "accepted by Brevo"; exit $? ;;
  server) server_checks; public_checks ;;
  outside) public_checks ;;
  *) echo "usage: monitor.sh server|outside|test [--dry-run]" >&2; exit 2 ;;
esac

if [ "$DRY" = --dry-run ]; then
  printf 'ok    %s\n' "${OKS[@]}"
  for f in "${FAILS[@]}"; do printf 'FAIL  %s: %s\n' "${f%%|*}" "${f#*|}"; done
  exit 0
fi

NOW=$(date -u +%s); NEW=""; BACK=""; PENDING=(); RECOVERED=()
key_of() { printf '%s/%s-%s' "$STATE" "$MODE" "$(printf '%s' "$1" | tr -c 'A-Za-z0-9.-' _)"; }
for f in "${FAILS[@]}"; do
  k=$(key_of "${f%%|*}"); n=$(( $(cat "$k.fails" 2>/dev/null || echo 0) + 1 )); echo "$n" > "$k.fails"
  [ "$n" -ge 2 ] || continue
  if [ $(( NOW - $(cat "$k.alerted" 2>/dev/null || echo 0) )) -ge 86400 ]; then NEW+="- ${f#*|}"$'\n'; PENDING+=("$k"); fi
done
for o in "${OKS[@]}"; do
  k=$(key_of "$o"); rm -f "$k.fails"
  if [ -f "$k.alerted" ]; then BACK+="- $o"$'\n'; RECOVERED+=("$k"); fi
done
if [ -n "$NEW" ]; then
  send "[Cirava] Problem on $HOST" "Checked $(date -u +'%F %H:%M') UTC from $HOST ($MODE):"$'\n\n'"$NEW"$'\n'"What to do: docs/ops/runbooks.md." \
    && for k in "${PENDING[@]}"; do echo "$NOW" > "$k.alerted"; done
fi
if [ -n "$BACK" ]; then
  send "[Cirava] Recovered on $HOST" "Back to normal at $(date -u +'%F %H:%M') UTC:"$'\n\n'"$BACK" && for k in "${RECOVERED[@]}"; do rm -f "$k.alerted"; done
fi
echo "$NOW ok=${#OKS[@]} failing=${#FAILS[@]}" > "$STATE/last-run"
find "$STATE" -name 'sent-*' -mtime +7 -delete
