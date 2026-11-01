#!/bin/sh
# Prints fresh random secrets in .env form. Append once, never commit the result:
#   sh scripts/generate-secrets.sh >> .env
# Run it again only for a new installation: changing these on a running one locks the backend out
# of its own database, and a new pepper invalidates every sign-in code in flight.
set -eu
rand() { openssl rand -base64 48 | tr -d '\n/+=' | cut -c1-"$1"; }
echo "# Generated $(date -u +%Y-%m-%dT%H:%M:%SZ) by scripts/generate-secrets.sh"
echo "CIRAVA_DB_MIGRATION_PASSWORD=$(rand 40)"
echo "CIRAVA_DB_PASSWORD=$(rand 40)"
echo "CIRAVA_REDIS_PASSWORD=$(rand 40)"
echo "CIRAVA_AUTH_PEPPER=$(rand 48)"
echo "CIRAVA_TURN_SECRET=$(rand 48)"
echo "CIRAVA_PLAY_RTDN_SECRET=$(rand 48)"
