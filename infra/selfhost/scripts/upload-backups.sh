#!/bin/sh
# Copies new nightly dumps from ./backups to the off-machine Object Storage bucket (2026-11-22).
# CIRAVA_BACKUP_UPLOAD_URL is a write-only link from infra/oracle/backup-bucket.mjs: it can add objects but
# never read, list or delete them. Kept in .env.host (root only, not given to any container); .env is read
# as well for a machine set up before that file existed. Already-uploaded names are in backups/.uploaded.
# Run by cron every 6 hours as root (/etc/cron.d/cirava-backup-upload: the dumps are root-owned); safe to
# run by hand with sudo.
#
# 2026-11-24: refuses anything that is not a PostgreSQL archive of a believable size (a zero-byte file was
# uploaded as a backup on 22 November), and one failure no longer stops the rest.
set -u
cd "$(dirname "$0")/.."
URL=$(cat .env.host .env 2>/dev/null | sed -n 's/^CIRAVA_BACKUP_UPLOAD_URL=//p' | head -n 1)
[ -n "$URL" ] || { echo "CIRAVA_BACKUP_UPLOAD_URL is not set" >&2; exit 1; }
DONE=backups/.uploaded
failed=0
umask 077
touch "$DONE"
for f in backups/cirava-*.dump; do
  [ -e "$f" ] || continue
  name=$(basename "$f")
  grep -qx "$name" "$DONE" && continue
  if [ "$(head -c 5 "$f")" != "PGDMP" ] || [ "$(wc -c < "$f")" -lt 20000 ]; then
    echo "$(date -u +%FT%TZ) REFUSED $name: not a complete PostgreSQL archive" >&2; failed=1; continue
  fi
  if curl -fsS --retry 3 --max-time 300 --upload-file "$f" "$URL$name" -o /dev/null; then
    echo "$name" >> "$DONE"
    date -u +%s > backups/.last-upload
    echo "$(date -u +%FT%TZ) uploaded $name"
  else
    echo "$(date -u +%FT%TZ) upload FAILED $name" >&2; failed=1
  fi
done
exit $failed
