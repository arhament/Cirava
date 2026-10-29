#!/usr/bin/env bash
# Installs the debug APK on a device whose adb file-transfer channel is broken (HyperOS on the
# project's Xiaomi): `adb push` reports success and leaves no file, and `adb install` hangs, because
# both use adb's sync service. A staged package-manager session over the *shell* channel works.
#   bash infra/local/install-debug.sh <serial> [apk]
set -euo pipefail
SERIAL="${1:?serial}"; APK="${2:-app/build/outputs/apk/debug/app-debug.apk}"
ADB="${ADB:-adb}"; SIZE=$(stat -c %s "$APK")
SESSION=$("$ADB" -s "$SERIAL" shell "pm install-create -r -t -S $SIZE" | grep -o '\[[0-9]*\]' | tr -d '[]')
[ -n "$SESSION" ] || { echo "could not create an install session" >&2; exit 1; }
"$ADB" -s "$SERIAL" exec-in "pm install-write -S $SIZE $SESSION base.apk -" < "$APK"
"$ADB" -s "$SERIAL" shell "pm install-commit $SESSION"
"$ADB" -s "$SERIAL" shell "dumpsys package com.cirava.app | grep lastUpdateTime"
