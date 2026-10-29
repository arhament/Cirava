#!/usr/bin/env bash
# Installs the debug APK on a device whose adb file-transfer channel is broken (HyperOS on the
# project's Xiaomi): `adb push` reports success and leaves no file, and `adb install` hangs, because
# both use adb's sync service. The *shell* channel is intact, so the APK is copied through it and
# installed from the phone's own copy with a staged package-manager session.
#
#   bash infra/local/install-debug.sh <serial> [apk]
#
# Works over USB or wireless debugging (`adb connect <ip>:<port>`); the latter avoids this phone's
# USB link, which drops during large transfers and leaves adbd hung until the cable is replugged.
#
# The copy is checked by size before installing: `exec-in` returns when *this* side has finished
# sending, not when the phone has finished writing, and committing a session on a half-written file
# fails with "Files still open".
set -euo pipefail
SERIAL="${1:?serial}"; APK="${2:-app/build/outputs/apk/debug/app-debug.apk}"
ADB="${ADB:-adb}"; SIZE=$(stat -c %s "$APK"); REMOTE=/data/local/tmp/cirava-debug.apk
sh_() { "$ADB" -s "$SERIAL" shell "$@"; }

"$ADB" -s "$SERIAL" exec-in "cat > $REMOTE" < "$APK"
for _ in $(seq 1 60); do
  [ "$(sh_ "stat -c %s $REMOTE 2>/dev/null" | tr -d '\r')" = "$SIZE" ] && break
  sleep 2
done
[ "$(sh_ "stat -c %s $REMOTE" | tr -d '\r')" = "$SIZE" ] || { echo "copy incomplete on the device" >&2; exit 1; }

SESSION=$(sh_ "pm install-create -r -t -S $SIZE" | grep -o '\[[0-9]*\]' | tr -d '[]')
[ -n "$SESSION" ] || { echo "could not create an install session" >&2; exit 1; }
sh_ "pm install-write -S $SIZE $SESSION base.apk $REMOTE" || { sh_ "pm install-abandon $SESSION"; exit 1; }
sh_ "pm install-commit $SESSION"
sh_ "rm -f $REMOTE; dumpsys package com.cirava.app | grep lastUpdateTime"
