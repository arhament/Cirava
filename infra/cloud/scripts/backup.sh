#!/usr/bin/env bash
# An off-site logical backup of the hosted database, encrypted before it touches disk.
# Neon keeps point-in-time history for the free plan's retention window; this is the copy
# you own. Run before every production migration and on a schedule you keep yourself.
#   NEON_OWNER_URL=postgres://cirava_migrator:...@host/cirava?sslmode=require \
#   infra/cloud/scripts/backup.sh /secure/backups
# Needs: docker (for pg_dump 17), gpg with a recipient key set in BACKUP_GPG_RECIPIENT.
set -euo pipefail
DEST="${1:?destination directory}"; : "${NEON_OWNER_URL:?}"; : "${BACKUP_GPG_RECIPIENT:?}"
STAMP="$(date -u +%Y%m%dT%H%M%SZ)"
OUT="$DEST/cirava-$STAMP.dump.gpg"
mkdir -p "$DEST"
docker run --rm -e PGPASSWORD postgres:17-alpine pg_dump --format=custom --no-owner --no-privileges "$NEON_OWNER_URL" \
  | gpg --encrypt --recipient "$BACKUP_GPG_RECIPIENT" --output "$OUT"
echo "wrote $OUT ($(stat -c %s "$OUT" 2>/dev/null || stat -f %z "$OUT") bytes)"
echo "restore drill: gpg --decrypt $OUT | docker run --rm -i postgres:17-alpine pg_restore --dbname=<empty database url> --no-owner"
