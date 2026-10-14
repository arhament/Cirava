#!/usr/bin/env bash
# The Phase 17 battery measurement (acceptance gate 3), four conditions on one phone.
#   infra/local/battery-probe.sh <adb-serial> <minutes-per-condition> [A|B|C|D ...]
#
# WHAT THIS MEASURES, AND WHAT IT DOES NOT
#
# The phone is tethered for adb, so it is charging, and a charging phone's battery level cannot
# fall. `dumpsys battery unplug` makes the framework *believe* it is discharging, which is what makes
# `batterystats` accumulate — so what comes out is Android's own **modelled** estimate from its power
# profile (CPU time, sensor time, radio time x coefficients), not an observed battery-level delta.
#
# That distinction is the whole reason this script exists rather than a claim in a document:
#   - a modelled per-uid figure is comparable between two conditions on the same phone, which is what
#     "does feature X cost more than idle" actually needs;
#   - it is NOT a percent-per-hour figure and must never be reported as one;
#   - a true percent-per-hour measurement needs the phone physically unplugged for long enough that a
#     whole-percent step is small against the change, and that needs a person to unplug it.
#   - `batterystats` attributes the display globally, not to a uid, so none of these numbers includes
#     the screen. A condition that keeps the screen lit costs a user more than its number says.
#
# The start and end battery level are recorded anyway, so a reader can see they did not move.
#
# The conditions
#   A  app force-stopped                       the floor: what this uid costs when it is not running
#   B  app in the foreground, no collection    a Compose app's own cost
#   C  ForegroundUse collection                the map, navigation and an active trip (one plan, one cadence)
#   D  continuous sharing, app backgrounded    the real foreground service, real GPS, real uploads, classification
#
# B, C and D are held by `BatteryHoldTest`, which resets the counters *inside* the app's process once
# its condition is established — so a sign-in, a circle and a grant are not counted as sharing. A is
# measured from here, because there is no process to hold it in. Run over whichever transport is
# stable; nothing here touches Wi-Fi.
set -u
D="${1:?adb serial}"
MINUTES="${2:?minutes per condition}"
shift 2
CONDITIONS=("$@")
[ "${#CONDITIONS[@]}" -eq 0 ] && CONDITIONS=(A B C D)

PKG=com.cirava.app
RUNNER="$PKG.test/androidx.test.runner.AndroidJUnitRunner"
CLASS=com.cirava.app.data.location.cloud.BatteryHoldTest
LOGS="${CIRAVA_LOG_DIR:-${TEMP:-/tmp}}"
TAG=CiravaBatteryHold

a() { adb -s "$D" shell "$@" 2>/dev/null; }
say() { printf '%-26s %s\n' "$1" "$2"; }

# The screen must not time out mid-condition, and it is deliberately left ON for all four: turning it
# off takes wireless debugging with it on this MIUI device, which loses the run. Doze and app standby
# are therefore in none of these measurements, and that is stated in the report rather than glossed.
a svc power stayon true >/dev/null

uid_tag() {
  local uid
  uid="$(a "cmd package list packages -U $PKG" | grep -m1 "^package:$PKG uid:" | tr -dc '0-9')"
  [ -n "$uid" ] && echo "u0a$(( uid - 10000 ))"
}
UIDTAG="$(uid_tag)"
[ -z "$UIDTAG" ] && { echo "cannot resolve $PKG's uid on $D -- is it installed?"; exit 2; }

echo "== Phase 17 battery measurement on $D =="
say "package uid" "$UIDTAG"
say "minutes per condition" "$MINUTES"
say "conditions" "${CONDITIONS[*]}"
echo

# ---- condition A, measured from here ------------------------------------------------------------
condition_a() {
  echo "---- A  app force-stopped (the floor) ----"
  a "am force-stop $PKG" >/dev/null
  a "am force-stop $PKG.test" >/dev/null
  local start_level start_screen started
  a dumpsys battery unplug >/dev/null
  a dumpsys batterystats --reset >/dev/null
  start_level="$(a dumpsys battery | grep -m1 'level:' | tr -dc '0-9')"
  start_screen="$(a dumpsys deviceidle get screen | tr -d '\r\n')"
  started=$(date +%s)

  sleep $(( MINUTES * 60 ))

  local elapsed stats end_level end_screen line mah network
  elapsed=$(( $(date +%s) - started ))
  stats="$(a dumpsys batterystats)"
  end_level="$(a dumpsys battery | grep -m1 'level:' | tr -dc '0-9')"
  end_screen="$(a dumpsys deviceidle get screen | tr -d '\r\n')"
  network="$(a 'cmd -w wifi status' | head -1 | tr -d '\r\n')"
  a dumpsys battery reset >/dev/null

  line="$(printf '%s' "$stats" | tr -d '\r' | grep -m1 -E "^ +UID $UIDTAG:" | sed 's/^ *//')"
  mah="$(printf '%s' "$line" | sed -n 's/^UID [^:]*: \([0-9.]*\).*/\1/p')"

  say "uid" "$UIDTAG"
  say "duration" "$(( elapsed / 60 )) min $(( elapsed % 60 )) s"
  say "battery level start/end" "${start_level}% / ${end_level}%  (on USB power: a level that did not fall proves nothing)"
  say "screen on start/end" "$start_screen / $end_screen"
  say "network" "$network"
  say "major active features" "none -- the process is not running"
  local pid
  pid="$(a "pidof $PKG" | tr -d '\r\n')"
  say "state at the end" "${pid:+STILL RUNNING (pid $pid) -- the condition is broken}${pid:-no process, as the condition requires}"
  if [ -n "$mah" ]; then
    say "modelled uid cost" "$mah mAh"
    say "modelled per hour" "$(awk -v m="$mah" -v s="$elapsed" 'BEGIN{printf "%.3f", m*3600/s}') mAh/h"
  else
    say "modelled uid cost" "below the per-uid reporting cut-off"
    say "modelled per hour" "n/a"
  fi
  say "batterystats uid line" "${line:-(this uid is not in the estimate block)}"
  echo "---- end A ----"
  echo
}

# Wireless debugging on this phone drops the transport without warning, and a dropped transport used
# to lose a twelve-minute hold that had already finished on the device. So reconnect rather than fail.
reconnect() {
  case "$D" in
    *:*) adb disconnect "$D" >/dev/null 2>&1; adb connect "$D" >/dev/null 2>&1 ;;
    *) adb reconnect offline >/dev/null 2>&1 ;;
  esac
  sleep 2
}

online() { adb devices | grep -q "^$D[[:space:]]*device"; }

# ---- conditions B, C, D: held inside the app's own process --------------------------------------
#
# **`-w` is required, not a preference.** `BatteryHoldTest` resets the counters through
# `UiAutomation.executeShellCommand`, and that connection is owned by the `am instrument` shell
# process. Run detached, that shell returns at once, the `UiAutomationConnection` binder dies with
# it, and the test's first `shell()` call blocks forever: one run sat for six minutes past
# `TestRunner: started:` without reaching its own `begin` marker. `-w` is what keeps the connection
# alive for the length of the hold.
#
# The cost of `-w` is that the run is held open by the adb transport, and this phone's wireless
# debugging drops without warning. So the report is *also* read back from logcat afterwards: if the
# transport died after the hold finished and logged its result, the measurement is still recovered,
# and the attempt is retried once otherwise. `BatteryHoldTest` logs a `begin` marker so that "no
# output yet" and "never started" are distinguishable -- `am instrument` exits 0 for both.
read_report() {
  adb -s "$D" logcat -d -s "$TAG:I" 2>/dev/null | sed -n "s/.*$TAG *: //p"
}

attempt_held() { # letter, method, log, required-state-substring
  local letter="$1" method="$2" log="$3" need="${4:-}"
  # Cold, every time. Two reasons, and the second one cost an afternoon: a condition measured on a
  # process that was already warm is not the same condition, and `ActivityScenario.launch` hangs
  # waiting for RESUMED when a previous aborted run left its own scenario holding the task — the
  # launcher stays on top, the test never reaches its first log line, and `am instrument` reports
  # nothing at all. Launching the activity by hand at that point works fine, which is what rules out
  # the app and points at the leftover.
  a "am force-stop $PKG" >/dev/null
  a "am force-stop $PKG.test" >/dev/null
  sleep 2
  a "logcat -G 16M" >/dev/null
  a "logcat -c" >/dev/null
  timeout $(( MINUTES * 60 + 900 )) adb -s "$D" shell \
    am instrument -w -r -e class "$CLASS#$method" -e holdMinutes "$MINUTES" "$RUNNER" > "$log" 2>&1

  online || reconnect
  local report
  report="$(read_report)"
  if printf '%s' "$report" | grep -q "^---- end "; then
    printf '%s\n' "$report" | sed 's/^/   /'
    # A report is not a measurement. `BatteryHoldTest` asserts the condition at the *end* of the
    # window and prints what it found; this is where that verdict is enforced. Condition D produced a
    # beautiful 0.483 mAh/h for "continuous sharing" while `publication=Preparing` and the uid line
    # carried no `gnss=` term at all -- the phone was stationary, the production plan's 25 m
    # displacement threshold meant the platform owed it no fixes, and nothing was ever published.
    # Without this check that number would have been quoted as the cost of sharing.
    if [ -n "$need" ] && ! printf '%s' "$report" | grep -q "state at the end.*$need"; then
      echo "   ** CONDITION NOT ESTABLISHED: the end state does not contain '$need' **"
      echo "   ** the number above measures something, but not $letter -- do not quote it **"
      return 1
    fi
    return 0
  fi
  if ! printf '%s' "$report" | grep -q "^---- begin "; then
    echo "   ** the hold never started -- read $log (a skipped assumption looks like this too) **"
    grep -m2 -E "INSTRUMENTATION_RESULT|assumption|stack=java\.lang|Error" "$log" | sed 's/^/      /'
  else
    echo "   ** the hold started and did not report -- read $log **"
  fi
  return 1
}

condition_held() { # letter, test method, required-state-substring
  local letter="$1" method="$2" need="${3:-}"
  echo "---- $letter  $method ----"
  if ! attempt_held "$letter" "$method" "$LOGS/battery-$letter.log" "$need"; then
    echo "   retrying $letter once"
    online || reconnect
    if ! attempt_held "$letter" "$method" "$LOGS/battery-$letter-retry.log" "$need"; then
      echo "---- end $letter ----"; echo
      return 1
    fi
  fi
  echo "---- end $letter ----"
  echo
}

failed=0
for c in "${CONDITIONS[@]}"; do
  case "$c" in
    A|a) condition_a ;;
    # The third argument is what the end state must say, or the window measured something else.
    B|b) condition_held B b_appInForegroundWithNoCollection "app still resumed" || failed=$((failed+1)) ;;
    C|c) condition_held C c_foregroundCollectionTheMapAndNavigationCadence "hasFix=true" || failed=$((failed+1)) ;;
    D|d) condition_held D d_continuousSharingWithUploadAndClassification "publication=Sharing" || failed=$((failed+1)) ;;
    *) echo "unknown condition: $c" ;;
  esac
done

a svc power stayon false >/dev/null
if [ "$failed" -eq 0 ]; then
  echo "all requested conditions produced a measurement"
else
  echo "$failed condition(s) produced no measurement -- do not fill the gap with an estimate"
fi
exit "$failed"
