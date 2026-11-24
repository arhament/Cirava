#!/bin/sh
# The nightly database dump (2026-11-24). Runs in the `backup` container; see docker-compose.yml.
#
# The loop this replaces wrote straight to the final file. On 2026-11-22 the database was still starting,
# pg_dump was refused, and the empty file it left counted as that day's backup, was uploaded, and would
# have pushed a good one out of the 14 kept. Here a dump is only ever called cirava-<time>.dump once it is
# complete and pg_restore can read it and finds the accounts table in it; a failure is retried.
#
#   backup.sh loop    once a day for ever (a restart does not take an extra one)
#   backup.sh once    one now; the exit status says whether it worked
set -u
DIR=${BACKUP_DIR:-/backups}
KEEP=${BACKUP_KEEP:-14}
EVERY=${BACKUP_EVERY_SECONDS:-86400}
RETRY=${BACKUP_RETRY_SECONDS:-300}
umask 077

# A readable custom-format archive that holds the accounts table's rows. Listed to a variable first: with
# grep -q at the end of a pipe, pg_restore can be killed by SIGPIPE.
valid() {
  [ -s "$1" ] || return 1
  listing=$(pg_restore --list "$1" 2>/dev/null) || return 1
  case "$listing" in *"TABLE DATA public accounts "*) return 0 ;; *) return 1 ;; esac
}

# Newest KEEP good dumps stay. An unreadable one is set aside (never counted, never uploaded).
prune() {
  kept=0
  for f in $(ls -1t "$DIR"/cirava-*.dump 2>/dev/null); do
    if valid "$f"; then
      kept=$((kept + 1))
      [ "$kept" -le "$KEEP" ] || rm -f "$f"
    else
      mv "$f" "$f.invalid" && echo "set aside unreadable $(basename "$f")" >&2
    fi
  done
}

dump_once() {
  name=cirava-$(date -u +%Y%m%dT%H%M%SZ).dump
  tmp=$DIR/.$name.partial
  rm -f "$DIR"/.cirava-*.partial
  if pg_dump -h "${BACKUP_DB_HOST:-db}" -U cirava_migrator -d cirava -Fc -f "$tmp" && valid "$tmp"; then
    chmod 600 "$tmp" && mv "$tmp" "$DIR/$name" && date -u +%s > "$DIR/.last-success"
    echo "backup $name $(wc -c < "$DIR/$name") bytes"
    prune
    return 0
  fi
  rm -f "$tmp"
  date -u +%s > "$DIR/.last-failure"
  echo "backup FAILED" >&2
  return 1
}

chmod 700 "$DIR"
find "$DIR" -maxdepth 1 -type f -name '*.dump' -exec chmod 600 {} +

case "${1:-loop}" in
  once) dump_once; exit $? ;;
  loop)
    while true; do
      last=$(cat "$DIR/.last-success" 2>/dev/null || echo 0)
      wait=$(( last + EVERY - $(date -u +%s) ))
      if [ "$wait" -gt 0 ]; then sleep "$wait"; continue; fi
      dump_once || sleep "$RETRY"
    done ;;
  *) echo "usage: backup.sh loop|once" >&2; exit 2 ;;
esac
