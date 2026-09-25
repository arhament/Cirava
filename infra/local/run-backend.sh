#!/usr/bin/env bash
# Starts the installed local backend (`./gradlew :backend:installDist` first) with the developer's
# local secrets from infra/local/local.env — a git-ignored KEY=VALUE file, never committed and never
# pasted anywhere. Copy local.env.example to local.env and fill it in. Logs go to $CIRAVA_LOG_DIR
# (default: the system temp dir), never to the repository.
#
# A value already in the environment wins over the file, so a single run can be redirected without
# editing it — e.g. `CIRAVA_EMAIL_PROVIDER=local bash infra/local/run-backend.sh` keeps sign-in codes
# in the in-memory sink (which is what the device suite reads through /v1/_local/mail).
set -u
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
ENV_FILE="$HERE/local.env"
if [ -f "$ENV_FILE" ]; then
  while IFS='=' read -r key value; do
    case "$key" in '' | \#*) continue ;; esac
    eval "current=\${$key-}"
    [ -n "$current" ] || export "$key=$value"
  done < "$ENV_FILE"
fi
# The device suite signs in 12 times per run; the production default (10 per 10 min) is right for
# production and wrong for a LAN test backend (TESTING.md).
export CIRAVA_AUTH_EMAIL_STARTS_PER_CLIENT="${CIRAVA_AUTH_EMAIL_STARTS_PER_CLIENT:-40}"
BIN="$ROOT/backend/build/install/backend/bin/backend"
case "$(uname -s)" in MINGW* | MSYS* | CYGWIN*) BIN="$BIN.bat" ;; esac
[ -x "$BIN" ] || [ -f "$BIN" ] || { echo "backend is not installed: run ./gradlew :backend:installDist" >&2; exit 1; }
LOG_DIR="${CIRAVA_LOG_DIR:-${TEMP:-/tmp}}"
echo "provider=${CIRAVA_EMAIL_PROVIDER:-local} sender=${CIRAVA_EMAIL_FROM_ADDRESS:+set} key=${CIRAVA_EMAIL_API_KEY:+set} logs=$LOG_DIR/cirava-backend.log"
# The sink is right for the device suite and silently wrong for a person signing in on the phone:
# codes go to memory and no mail is sent, with nothing on the device to say so. Because an explicit
# environment value beats the file, `CIRAVA_EMAIL_PROVIDER=local ...` for one suite run is easy to
# leave behind. Say so loudly when the file asked for a real provider and this run overrode it.
if [ "${CIRAVA_EMAIL_PROVIDER:-local}" = "local" ] && [ -f "$ENV_FILE" ] && grep -q '^CIRAVA_EMAIL_PROVIDER=brevo' "$ENV_FILE"; then
  echo "WARNING: local.env asks for brevo, but this run uses the in-memory sink." >&2
  echo "         No sign-in email will be sent; read codes at GET /v1/_local/mail?to=<address>." >&2
  echo "         Start without CIRAVA_EMAIL_PROVIDER=local to send real mail." >&2
fi
cd "$ROOT" && exec "$BIN" > "$LOG_DIR/cirava-backend.log" 2> "$LOG_DIR/cirava-backend.err"
