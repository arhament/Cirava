#!/bin/sh
# Renders the Play listing graphics from the sources beside this script with headless Microsoft Edge
# (Chrome's new headless mode hung here without writing a file, 2026-11-02):
#   sh docs/store/graphics/render.sh
# icon-512.png (Play icon) and feature-graphic.png (1024 x 500). A throwaway profile keeps the
# browser's own profile untouched.
set -e
here=$(cd "$(dirname "$0")" && pwd -W 2>/dev/null || pwd)
browser=${BROWSER_EXE:-"/c/Program Files (x86)/Microsoft/Edge/Application/msedge.exe"}
profile=$(mktemp -d); command -v cygpath >/dev/null && profile=$(cygpath -w "$profile")   # the browser needs a Windows path
shot() { timeout 60 "$browser" --headless --disable-gpu --no-first-run --hide-scrollbars --force-device-scale-factor=1 \
  --user-data-dir="$profile" --window-size="$2" --screenshot="$here/$3" "file:///$here/$1" || true
  n=0; while [ ! -s "$here/$3" ] && [ $n -lt 30 ]; do sleep 1; n=$((n+1)); done   # the launcher can return before the file is written
  test -s "$here/$3" || { echo "not rendered: $3" >&2; exit 1; }; }
rm -f "$here/icon-512.png" "$here/feature-graphic.png"
shot icon.html 512,512 icon-512.png
shot feature-graphic.html 1024,500 feature-graphic.png
rm -rf "$profile" 2>/dev/null || true   # the browser may still hold its lock file for a moment
ls -l "$here"/*.png
