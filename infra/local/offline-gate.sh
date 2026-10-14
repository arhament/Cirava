#!/usr/bin/env bash
# The offline gate (Phase 17 Checkpoint I), orchestrated.
#   infra/local/offline-gate.sh <adb-serial>
#
# `OfflineGateTest` is four phases because the thing being proved is that a queued send survives the
# app's process dying, and a single test cannot survive its own process. This script is the part that
# has to happen between them: turning the phone's network off and on, killing the app, and waiting for
# each of those to actually be true rather than sleeping and hoping.
#
# Run it over **USB**: it disables Wi-Fi, which takes an `adb connect` transport with it. Install over
# Wi-Fi first if USB is dropping large transfers (TESTING.md).
set -u
D="${1:?adb serial -- use the USB one, since this disables Wi-Fi}"
R=com.cirava.app.test/androidx.test.runner.AndroidJUnitRunner
C=com.cirava.app.data.messaging.OfflineGateTest
LOGS="${CIRAVA_LOG_DIR:-${TEMP:-/tmp}}"
fails=0

say() { printf '%-62s %s\n' "$1" "$2"; }

phase() { # name, method
  local log="$LOGS/offline-gate-$2.log"
  # `-e offlineGate 1` is the phases' own gate: without it they skip, so an ordinary suite run does
  # not execute four tests that each assume the state the previous one left and a network this script
  # is the only thing that turns off.
  timeout 900 adb -s "$D" shell am instrument -w -r -e class "$C#$2" -e offlineGate 1 $R > "$log" 2>&1
  # Never the exit code: `am instrument` exits 0 on a run that never started.
  if grep -q "^OK (" "$log"; then
    say "$1" "OK"
  else
    say "$1" "**FAIL**"
    fails=$((fails + 1))
    grep -m1 -A 1 "stack=java.lang" "$log" | sed 's/^/      /'
  fi
}

wifi() { # enabled|disabled
  adb -s "$D" shell "cmd -w wifi set-wifi-enabled $1" >/dev/null 2>&1
}

# A validated network, not merely an associated one. MIUI reports Wi-Fi "enabled" well before it has a
# route, and a phase that starts in that window fails on backend reachability — which looks exactly
# like the offline behaviour the gate is testing, in the phase where it must not be true.
wait_online() {
  local i
  for i in $(seq 1 60); do
    if adb -s "$D" shell dumpsys connectivity 2>/dev/null | grep -qE "WIFI.*VALIDATED|Validated.*WIFI"; then return 0; fi
    sleep 2
  done
  echo "   (warning: the phone never reported a validated Wi-Fi network; continuing anyway)"
}

wait_offline() {
  local i
  for i in $(seq 1 30); do
    adb -s "$D" shell "cmd -w wifi status" 2>/dev/null | grep -q "Wifi is disabled" && return 0
    sleep 1
  done
}

# Sign-in is rate limited per address, and this gate signs the same two fixed addresses in every run.
# Clearing the counters is the honest fix: the limit is right for production and wrong for a gate that
# re-runs, and raising it in config would weaken the thing being limited.
clear_rate_limits() {
  docker exec cirava-local-redis-1 sh -c \
    'redis-cli --scan --pattern "rl:auth-*" | while read k; do redis-cli del "$k" >/dev/null; done' >/dev/null 2>&1 || true
}

echo "== offline gate on $D =="
echo

wifi enabled; wait_online; clear_rate_limits
phase "A  online: sign in, circle, conversation" "a_signInAndOpenAConversation"

wifi disabled; wait_offline
say "   network" "off"
phase "B  offline: send, pending, encrypted at rest" "b_sendWhileOfflineAndCheckItIsPendingAndEncrypted"

adb -s "$D" shell am force-stop com.cirava.app >/dev/null 2>&1
adb -s "$D" shell am force-stop com.cirava.app.test >/dev/null 2>&1
say "   app process" "killed"
phase "C  offline: the queued send survived the kill" "c_thePendingSendSurvivedTheProcessDying"

wifi enabled; wait_online
say "   network" "on"
phase "D  online: it reaches the server exactly once" "d_itReachesTheServerExactlyOnce"

echo
if [ "$fails" -eq 0 ]; then
  echo "OFFLINE GATE (device phases): all four phases passed"
  echo "now run infra/local/offline-gate-rows.sh for the server half"
else
  echo "OFFLINE GATE (device phases): $fails phase(s) FAILED"
fi
exit "$fails"
