# Moderation security fixes: pre-deployment checklist (approved and carried out 29 Nov 2026)

**Done, on the owner's approval.** A: backend `a09a954` deployed ~14:52 UTC (dump `cirava-20261129T144946Z.dump`, rollback
`prebuilt/app.prev-4a75fe6`), V031 applied, health 200, the Xiaomi's next position accepted at 14:54:02; moderation
refused everyone, including with the old `-e CIRAVA_MODERATORS` trick. C: wrapper installed `root:root 0750`. B: `secrets/moderators` =
`arham`, `root:root 0644`, read-only in the container. D: login `arham` (groups `arham`, `users`), the owner's own
ed25519 key `SHA256:S6LAuaMj…PU+J7o`, sudoers allowing only the wrapper (`visudo` OK). Verified as `arham`: `sudo -l` lists
only the wrapper; `docker ps` denied; any other root command refused; `.env` unreadable; `queue` works; path traversal
rejected; a typed `CIRAVA_MODERATOR` refused by sudo; journal entry `user=arham` from root. Not yet verified: a decision
recorded as `arham` (no open report exists; none was invented), and the owner's own SSH login with the new key.

Original plan follows.

Nothing below had been done when this was written. Production runs backend `4a75fe6` (schema V030). This deploys master plus branch
`feature/moderation-notices` (once merged): findings M-1, P-1, R-1, R-2, R-5 and the owner's decisions R-3, R-4 and the
14-day target. One new migration, V031 (adds three nullable columns to `moderation_actions`; nothing rewritten).

## 1. Final review of the design

| Item | Decision | Evidence |
|---|---|---|
| Allowlist | A file, `secrets/moderators` on the host, read-only at `/run/secrets/moderators` in the container. Never an environment variable | `ModerateCommand.moderatorsFromFile`; test: the source no longer reads `CIRAVA_MODERATORS` |
| Who may change it | Root only (`root:root 0644`). The folder is `ubuntu 711`, so `ubuntu` could replace the file; `ubuntu` is root-equivalent anyway (passwordless sudo, docker group) | Server, read-only, 29 Nov |
| Moderator identity | `SUDO_USER`, set by sudo itself, passed by the wrapper as `CIRAVA_MODERATOR`. A moderator whose sudo rule allows only the wrapper cannot change it | `infra/selfhost/scripts/cirava-moderate` |
| Wrapper input | Only `queue/show/claim/decide/lift`; the id must be a UUID (blocks path traversal in `--photo`); login names limited to `[a-z0-9_-]`; fixed `PATH`; refuses to run except as root via sudo | Same |
| Second record | `logger -t cirava-moderate` as root: `journalctl -t cirava-moderate _UID=0` (entries from other UIDs are forgeries) | Same |
| Real SSH actor | Only real if each human has **their own login and key** and is **not** in the `docker` group. Today the only login with access is the shared `ubuntu`; through it, the record says `ubuntu` | Section 2 creates a personal login |
| Residual risk | Root (and the `docker` group) can bypass everything, including writing to the database. Documented, accepted | Runbook "Limit" |
| Evidence files | `--photo` → `~<login>/cirava-evidence/<id>.jpg`, `0600` in a `0700` folder; removed from the container | Wrapper |
| Notices | Every account action emailed (verified address) unless `--no-notify "<why>"`; recorded `Sent/Failed/Skipped`; failures logged | `ModerationService.noticeFor/deliver`; tests |
| Export | `moderationDecisionsAboutYou`: action, reason, until, time; never dismissals, escalations, report, reporter, evidence, moderator, note | `DataExportService`; test |
| Overdue | Queue marks OVERDUE after 14 days; owner emailed at `CIRAVA_CONTACT_EMAIL` at most once a day | Tests |

## 2. Exact server changes (in order, each needs your yes)

Replace `<login>` with the personal login you choose (for example your first name in lower case) and `<key.pub>` with
**your own new public key** (generated on your PC; never paste a private key anywhere).

**A. Backup and deploy the backend** (same procedure as 29 Nov):

```
docker exec cirava-backup-1 sh /backup.sh once
mv ~/cirava/selfhost/prebuilt/app ~/cirava/selfhost/prebuilt/app.prev-4a75fe6
mkdir ~/cirava/selfhost/prebuilt/app && tar -xzf /tmp/backend-<commit>.tgz -C ~/cirava/selfhost/prebuilt/app
cd ~/cirava/selfhost && docker compose -f docker-compose.yml -f docker-compose.funnel.yml -f docker-compose.oracle.yml up -d --build
curl -s -o /dev/null -w "%{http_code}\n" http://127.0.0.1:8081/health/ready     # expect 200; migrate log: V031 applied
```

After A and before B, the moderation command refuses everyone (no allowlist file): the safe direction.

**B. The allowlist file:**

```
printf '%s\n' <login> | sudo tee ~/cirava/selfhost/secrets/moderators >/dev/null
sudo chown root:root ~/cirava/selfhost/secrets/moderators && sudo chmod 0644 ~/cirava/selfhost/secrets/moderators
```

**C. The wrapper:**

```
sudo install -o root -g root -m 0750 /tmp/cirava-moderate /usr/local/sbin/cirava-moderate
```

**D. A personal login for you, with only the moderation command:**

```
sudo adduser --disabled-password --gecos "" <login>
sudo install -d -o <login> -g <login> -m 0700 /home/<login>/.ssh
sudo install -o <login> -g <login> -m 0600 /tmp/<key.pub> /home/<login>/.ssh/authorized_keys
echo "<login> ALL=(root) NOPASSWD: /usr/local/sbin/cirava-moderate" | sudo tee /etc/sudoers.d/cirava-moderate >/dev/null
sudo chmod 0440 /etc/sudoers.d/cirava-moderate && sudo visudo -cf /etc/sudoers.d/cirava-moderate
```

The new login is **not** added to `docker` or `sudo`. `ubuntu` stays as the administrator login.

## 3. Checks after each step

| After | Check | Expect |
|---|---|---|
| A | `/health/ready`, migrate log, the two phones still update | 200; V031 applied; positions within minutes |
| A | `docker exec cirava-backend-1 /app/bin/backend moderate queue` | `Refused: not a moderator` (no file yet) |
| B, C | `ssh <login>@server sudo cirava-moderate queue` | the queue; `journalctl -t cirava-moderate _UID=0` shows `user=<login>` |
| D | `ssh <login>@server docker ps` | permission denied |
| D | `ssh <login>@server sudo -l` | only `/usr/local/sbin/cirava-moderate` |
| D | `sudo cirava-moderate show ../../etc/x --photo` | `The second argument must be an id` |

## 4. Rollback

| Undo | Commands |
|---|---|
| Backend | `mv prebuilt/app prebuilt/app.failed && mv prebuilt/app.prev-4a75fe6 prebuilt/app && docker compose … up -d --build`. V031 only adds nullable columns; the old backend ignores them, so no database rollback is needed. If ever required: restore the dump taken in A |
| Allowlist | `sudo rm ~/cirava/selfhost/secrets/moderators` (moderation then refuses everyone) |
| Wrapper | `sudo rm /usr/local/sbin/cirava-moderate` |
| Login | `sudo rm /etc/sudoers.d/cirava-moderate && sudo deluser --remove-home <login>` |

## 5. Not part of this deploy

Terms acceptance (waits for the final legal text); the app's P-1 refresh reaches phones only with the next app build;
nothing is uploaded to Play.
