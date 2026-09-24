#!/usr/bin/env bash
# Starts the installed local backend (`./gradlew :backend:installDist` first) with the developer's
# local secrets from infra/local/local.env — a git-ignored KEY=VALUE file, never committed and never
# pasted anywhere. Copy local.env.example to local.env and fill it in. Logs go to $CIRAVA_LOG_DIR
# (default: the system temp dir), never to the repository.
set -u
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
ENV_FILE="$HERE/local.env"
if [ -f "$ENV_FILE" ]; then set -a; . "$ENV_FILE"; set +a; fi
# The device suite signs in 12 times per run; the production default (10 per 10 min) is right for
# production and wrong for a LAN test backend (TESTING.md).
export CIRAVA_AUTH_EMAIL_STARTS_PER_CLIENT="${CIRAVA_AUTH_EMAIL_STARTS_PER_CLIENT:-40}"
BIN="$ROOT/backend/build/install/backend/bin/backend"
case "$(uname -s)" in MINGW*|MSYS*|CYGWIN*) BIN="$BIN.bat";; esac
[ -x "$BIN" ] || [ -f "$BIN" ] || { echo "backend is not installed: run ./gradlew :backend:installDist" >&2; exit 1; }
LOG_DIR="${CIRAVA_LOG_DIR:-${TEMP:-/tmp}}"
echo "provider=${CIRAVA_EMAIL_PROVIDER:-local} sender=${CIRAVA_EMAIL_FROM_ADDRESS:+set} key=${CIRAVA_EMAIL_API_KEY:+set} logs=$LOG_DIR/cirava-backend.log"
cd "$ROOT" && exec "$BIN" > "$LOG_DIR/cirava-backend.log" 2> "$LOG_DIR/cirava-backend.err"
