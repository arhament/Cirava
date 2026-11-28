#!/usr/bin/env bash
# The day two people test Cirava on two phones (docs/ops/two-phone-test-plan.md). Each step is one command and
# none of them changes a phone setting, uninstalls anything or touches anybody's data. 2026-11-26.
#
#   bash infra/local/two-phone-day.sh check                 both phones: model, Android, Cirava version, notification
#                                                           permission, standby bucket, battery optimisation, power
#   bash infra/local/two-phone-day.sh install <apk> [serial] installs one release APK, updating in place, on the one
#                                                           phone named, else on both; refuses a debug or releaseCheck
#                                                           build, never uninstalls, and an update keeps the app's data
#   bash infra/local/two-phone-day.sh clean <serial>        lists Cirava's debug and test packages on that phone (the
#                                                           release app is never touched); with REMOVE=1 removes them
#   bash infra/local/two-phone-day.sh mark "<step>"         writes the time and the step to the day's log, so delays
#                                                           can be read against the server's own times later
#   bash infra/local/two-phone-day.sh server [minutes]      what the server did in the last N minutes (default 15):
#                                                           wake-ups sent per kind, refusals, server errors
#   bash infra/local/two-phone-day.sh shots "<name>"        a screenshot of each phone into the day's folder
#                                                           (screens Cirava marks private come out black)
#   bash infra/local/two-phone-day.sh tray                  what each phone's notification tray holds from Cirava:
#                                                           channel and time only, never the words
#
# Phones are found by `adb devices`; set PHONE_A / PHONE_B to serials to pick two of several.
# The day's folder: $CIRAVA_DAY (default ~/cirava-two-phone-YYYY-MM-DD). Nothing in it is sent anywhere.
set -u
ADB="${ADB:-D:/Android/Sdk/platform-tools/adb.exe}"
SSH_KEY="${CIRAVA_SSH_KEY:-D:/CiravaSecrets/cirava-server-ssh}"
SERVER="${CIRAVA_SERVER:-ubuntu@140.245.1.16}"
DAY="${CIRAVA_DAY:-$HOME/cirava-two-phone-$(date +%F)}"
PKG=com.cirava.app
mkdir -p "$DAY"

phones() {
  if [ -n "${PHONE_A:-}" ] && [ -n "${PHONE_B:-}" ]; then echo "$PHONE_A $PHONE_B"; return; fi
  "$ADB" devices | awk 'NR > 1 && $2 == "device" { print $1 }' | sort -u | head -n 2 | tr '\n' ' '
}
on() { "$ADB" -s "$1" shell "$2" 2>/dev/null | tr -d '\r'; }

check() {
  for p in $(phones); do
    echo "== $p: $(on "$p" 'getprop ro.product.manufacturer') $(on "$p" 'getprop ro.product.model'), Android $(on "$p" 'getprop ro.build.version.release')"
    local v; v=$(on "$p" "dumpsys package $PKG" | grep -m2 -oE 'versionName=[^ ]+|versionCode=[0-9]+' | tr '\n' ' ')
    echo "   Cirava: ${v:-not installed}"
    [ -z "$v" ] && continue
    echo "   notifications allowed: $(on "$p" "dumpsys package $PKG" | grep -c 'android.permission.POST_NOTIFICATIONS: granted=true')  (1 = yes)"
    echo "   standby bucket: $(on "$p" "am get-standby-bucket $PKG")  (10 active, 20 working set, 30 frequent, 40 rare, 45 restricted)"
    echo "   exempt from battery optimisation: $(on "$p" 'dumpsys deviceidle whitelist' | grep -c "$PKG")  (0 = no, the normal case)"
    echo "   on power: $(on "$p" 'dumpsys battery' | grep -cE '(AC|USB|Wireless) powered: true')  (0 = on battery, as a phone in a pocket is)"
    echo "   Xiaomi Autostart, if Xiaomi: Settings > Apps > Manage apps > Cirava (adb cannot read it)"
  done
}

install() {
  local apk="$1" only="${2:-}"
  [ -f "$apk" ] || { echo "no such file: $apk"; exit 1; }
  case "$apk" in *debug*|*releaseCheck*|*releasecheck*) echo "refused: only a release build is tested on people's phones"; exit 1 ;; esac
  local targets; targets=${only:-$(phones)}
  for p in $targets; do echo "== $p"; "$ADB" -s "$p" install -r "$apk" 2>&1 | tail -1; done
}

# Lists the test app, releaseCheck, and com.cirava.app only when it is a debuggable (debug) build. A release
# com.cirava.app is never listed or removed. Removing a debug build deletes that phone's Cirava data: use REMOVE=1
# only on a phone whose Cirava holds nothing anybody wants.
clean() {
  local p="$1" pkgs
  pkgs=$(on "$p" 'pm list packages' | sed 's/^package://' | grep -E '^com\.cirava\.app\.(test|releasecheck)$|^com\.cirava\.app\.releasecheck\.test$' || true)
  if on "$p" "dumpsys package $PKG" | grep -m1 "pkgFlags=" | grep -q DEBUGGABLE; then pkgs="$PKG $pkgs"; fi
  echo "== $p: $(echo $pkgs | wc -w) Cirava debug or test package(s)"; [ -n "$pkgs" ] && echo "$pkgs"
  [ "${REMOVE:-0}" = 1 ] || return 0
  for k in $pkgs; do echo "removing $k: $("$ADB" -s "$p" uninstall "$k" 2>&1 | tail -1)"; done
}

mark() { printf '%s\t%s\n' "$(date -u +%FT%TZ)" "$*" | tee -a "$DAY/steps.tsv"; }

server() {
  local m="${1:-15}"
  ssh -i "$SSH_KEY" -o BatchMode=yes "$SERVER" "docker logs --since ${m}m cirava-backend-1 2>&1" > "$DAY/server-$(date +%H%M).log"
  local f; f=$(ls -t "$DAY"/server-*.log | head -1)
  echo "wake-ups (event type, phones reached, failures):"
  grep -o 'push.fanout event=[^ ]* type=[^ ]* recipients=[0-9]* tokens=[0-9]* dead=[0-9]* failed=[a-z]*' "$f" | awk '{print $3, $5, $7}' | sort | uniq -c
  echo "answers 4xx: $(grep -cE ' -> 4[0-9][0-9]' "$f")   5xx: $(grep -cE ' -> 5[0-9][0-9]' "$f")   errors: $(grep -c ' ERROR ' "$f")"
  echo "saved: $f"
}

shots() {
  for p in $(phones); do "$ADB" -s "$p" exec-out screencap -p > "$DAY/$1-$p.png" && echo "$DAY/$1-$p.png"; done
}

tray() {
  for p in $(phones); do
    echo "== $p"
    on "$p" 'dumpsys notification --noredact' | grep -E "NotificationRecord\(.*pkg=$PKG" | sed -E 's/.*id=([0-9-]+).*channel=([^ ]*) .*/id \1, channel \2/' | head -20
  done
}

case "${1:-}" in
  check) check ;;
  install) install "${2:?apk}" "${3:-}" ;;
  clean) clean "${2:?serial}" ;;
  mark) shift; mark "$*" ;;
  server) server "${2:-15}" ;;
  shots) shots "${2:?name}" ;;
  tray) tray ;;
  *) sed -n '2,24p' "$0" ;;
esac
