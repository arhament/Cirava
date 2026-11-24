#!/bin/sh
# Checks backup.sh and upload-backups.sh without a database or a network, using stand-ins for pg_dump,
# pg_restore and curl (2026-11-24). Run anywhere with a POSIX shell: sh infra/selfhost/scripts/test-backup.sh
set -u
HERE=$(cd "$(dirname "$0")" && pwd)
W=$(mktemp -d) || exit 1
mkdir "$W/bin" "$W/backups" "$W/kit" "$W/kit/scripts" "$W/kit/backups"
fails=0
t() { if eval "$2"; then echo "ok    $1"; else echo "FAIL  $1"; fails=$((fails + 1)); fi; }

cat > "$W/bin/pg_dump" <<'STUB'
#!/bin/sh
while [ $# -gt 0 ]; do [ "$1" = -f ] && out=$2; shift; done
case "${FAKE_DUMP:-good}" in
  good) printf 'PGDMP' > "$out"; head -c 30000 /dev/zero >> "$out" ;;
  refused) : > "$out"; echo 'connection refused' >&2; exit 1 ;;
  empty) : > "$out" ;;
  truncated) printf 'PGDMP' > "$out" ;;
esac
STUB
cat > "$W/bin/pg_restore" <<'STUB'
#!/bin/sh
[ "$(wc -c < "$2")" -gt 20000 ] || exit 1
echo '4001; 0 16400 TABLE DATA public accounts cirava_migrator'
STUB
cat > "$W/bin/curl" <<'STUB'
#!/bin/sh
echo "$*" >> "$CURL_LOG"
exit "${FAKE_CURL:-0}"
STUB
chmod +x "$W/bin/"*
export PATH="$W/bin:$PATH" BACKUP_DIR="$W/backups" CURL_LOG="$W/curl.log"
count() { ls "$W/backups" | grep -c "$1"; }

for kind in refused empty truncated; do
  FAKE_DUMP=$kind sh "$HERE/backup.sh" once >/dev/null 2>&1; rc=$?
  t "a $kind dump fails" "[ $rc -ne 0 ]"
  t "a $kind dump leaves no backup file" "[ $(count 'cirava-.*dump') -eq 0 ] && [ ! -e '$W/backups/.last-success' ]"
done
sh "$HERE/backup.sh" once >/dev/null 2>&1; rc=$?
t "a good dump succeeds" "[ $rc -eq 0 ] && [ $(count '^cirava-.*\.dump$') -eq 1 ] && [ -s '$W/backups/.last-success' ]"
t "no partial file is left" "[ -z \"\$(ls -A '$W/backups' | grep partial)\" ]"

# An old zero-byte file beside 20 good ones: it must not take a place among the 14, nor survive as a dump.
i=10
while [ $i -lt 30 ]; do
  printf 'PGDMP' > "$W/backups/cirava-202601${i}T000000Z.dump"; head -c 30000 /dev/zero >> "$W/backups/cirava-202601${i}T000000Z.dump"
  touch -t "202601${i}0000" "$W/backups/cirava-202601${i}T000000Z.dump"; i=$((i + 1))
done
: > "$W/backups/cirava-20260201T000000Z.dump"
sleep 1; sh "$HERE/backup.sh" once >/dev/null 2>&1
t "14 good dumps are kept" "[ $(count '^cirava-.*\.dump$') -eq 14 ]"
t "the empty one is set aside" "[ -e '$W/backups/cirava-20260201T000000Z.dump.invalid' ]"
t "the newest is kept" "ls -1t '$W/backups' | grep '^cirava-2' | grep -q '^cirava-$(date -u +%Y%m%d)'"

cp "$HERE/upload-backups.sh" "$W/kit/scripts/"
echo 'CIRAVA_BACKUP_UPLOAD_URL=https://bucket.invalid/o/' > "$W/kit/.env.host"
: > "$W/kit/backups/cirava-a.dump"
printf 'PGDMP' > "$W/kit/backups/cirava-b.dump"; head -c 30000 /dev/zero >> "$W/kit/backups/cirava-b.dump"
sh "$W/kit/scripts/upload-backups.sh" >/dev/null 2>&1; rc=$?
t "an empty dump is refused and reported" "[ $rc -ne 0 ] && ! grep -q cirava-a '$CURL_LOG'"
t "the good one is still uploaded" "grep -q cirava-b.dump '$CURL_LOG' && grep -qx cirava-b.dump '$W/kit/backups/.uploaded'"
t "the upload time is recorded" "[ -s '$W/kit/backups/.last-upload' ]"
printf 'PGDMP' > "$W/kit/backups/cirava-c.dump"; head -c 30000 /dev/zero >> "$W/kit/backups/cirava-c.dump"
FAKE_CURL=22 sh "$W/kit/scripts/upload-backups.sh" >/dev/null 2>&1
t "a failed upload is tried again next time" "! grep -qx cirava-c.dump '$W/kit/backups/.uploaded'"

echo "scratch files: $W"
[ "$fails" -eq 0 ] && echo "all passed" || { echo "$fails failed"; exit 1; }
