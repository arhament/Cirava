#!/bin/sh
# Copies new nightly dumps from ./backups to the off-machine Object Storage bucket (2026-11-22).
# CIRAVA_BACKUP_UPLOAD_URL in .env is a write-only link from infra/oracle/backup-bucket.mjs: it can add
# objects but never read, list or delete them. Already-uploaded names are remembered in backups/.uploaded.
# Run by cron every 6 hours as root (/etc/cron.d/cirava-backup-upload: the dumps are root-owned); safe to
# run by hand with sudo.
set -eu
cd "$(dirname "$0")/.."
URL=$(sed -n 's/^CIRAVA_BACKUP_UPLOAD_URL=//p' .env)
[ -n "$URL" ] || { echo "CIRAVA_BACKUP_UPLOAD_URL is not set in .env" >&2; exit 1; }
DONE=backups/.uploaded
touch "$DONE"
for f in backups/cirava-*.dump; do
  [ -e "$f" ] || continue
  name=$(basename "$f")
  grep -qx "$name" "$DONE" && continue
  curl -fsS --retry 3 --upload-file "$f" "$URL$name" -o /dev/null
  echo "$name" >> "$DONE"
  echo "uploaded $name"
done
