# On-call runbooks

Phase 22. Each runbook says what you see, what it means, and what to do — in the order to do it.
Where a step was rehearsed on the local stack, the drill is named (`docs/ops/drills.md`).

The backend exposes `/health/live` (the process answers) and `/health/ready` (PostgreSQL and Redis
each answered within two seconds of being asked; a database that does not answer at all takes the
pool's 5-second connection timeout to be declared down). Logs are JSON with a `requestId` on every
request line; no log line carries a coordinate, a message body, an assistant question or answer, a
session description or a token.

## Readiness failing: `redis: unavailable`

*Means:* Redis is unreachable. Reads keep working (rate limits fail open for reads); every write is
refused with `503` and `Retry-After: 5` (rate limits fail closed for writes — deliberately: an
attacker's best moment is a degraded dependency). Realtime fan-out between instances pauses; phones
fall back to their poll.

1. Check the Redis provider's status page and the instance's metrics.
2. Do **not** restart the backend: it reconnects on its own. In the drill, writes succeeded again
   2.9 s after Redis returned (`failure-drills.mjs`).
3. Nothing is lost: Redis holds only rate-limit counters, passkey challenges, assistant proposals
   (10-minute lifetime) and the realtime bridge. A lost proposal means the person asks again.

## Readiness failing: `database: unavailable`

*Means:* PostgreSQL is unreachable. Every request that needs it is answered `503` with
`Retry-After: 5` (before Phase 22 these were `500`s), within the pool's 5-second timeout — never a
hang and never a false success.

1. Check the database provider's status and connection limits (pool size × instances must stay
   under the plan's limit).
2. Do **not** restart the backend: in the drill reads and writes succeeded again 3.7 s after
   PostgreSQL returned, without a restart.
3. If the database is lost rather than down, follow **Restore from backup** below.

## Restore from backup

Rehearsed by `infra/local/dr-restore-drill.sh` (24.5 s end to end for the local database). The drill
found that the procedure first written down left every table unreadable by the application; this
is the corrected one, also printed by `infra/cloud/scripts/backup.sh`:

1. Create an empty database **owned by `cirava_migrator`**, with the `postgis` extension.
2. Apply `infra/cloud/scripts/grant-app-role.sql` **before** restoring.
3. Restore **as the migrator**: `pg_restore --no-owner --role=cirava_migrator --dbname=<owner url>`.
4. Start the backend with `CIRAVA_DB_MIGRATE_ON_START=false`; check `/health/ready`, then sign in with a
   known account and read its circles.
5. Compare row counts table by table with the last known figures if you have them; the drill does this.
6. Point the service at the restored database. Anything written after the backup is gone — say so to
   people; do not imply otherwise.

**The hosted server (Oracle):** on the PC, `node infra/oracle/fetch-backup.mjs` lists the off-machine dumps and
`… latest <file>` downloads the newest good one. Rehearse or check any dump with
`infra/selfhost/scripts/restore-drill.sh` on the standby (last passed 2026-11-24, `docs/ops/drills.md`). To move
service to the standby after a real loss: it has the programs and secrets but **no data** (cleared 2026-11-24);
start its `db` alone, restore the newest dump into it, start the stack with
`-f docker-compose.micro.yml` as well, rename the dead machine in Tailscale, then `tailscale set
--hostname=cirava` and `tailscale funnel --bg http://127.0.0.1:8081` there. At most a day of writes is lost.

## An email from "Cirava monitor"

`infra/selfhost/scripts/monitor.sh` runs every 5 minutes on the live machine (35 checks) and, from outside, on the
standby (6 checks: name, health, pages, certificate). A check must fail twice running; a problem is repeated once
a day; recovery is announced. State: `/var/lib/cirava-monitor`, log: `/var/log/cirava-monitor.log`.
`sudo scripts/monitor.sh server --dry-run` shows everything now; `… test` sends a test email.

| Alert | First look |
|---|---|
| From cirava-micro: health not answering | The machine, Docker or Funnel is down: `ssh`, `docker ps`, `tailscale funnel status` |
| backup / backup-upload is N hours old | `docker logs cirava-backup-1`; `/var/log/cirava-backup-upload.log`; then `docker exec cirava-backup-1 sh /backup.sh once` |
| unreadable dump set aside | Look at why, then move the `.invalid` file out of `backups/` |
| events are stuck | **Outbox backlog** below |
| sign-in emails refused by Brevo | Usually a new sending address: Brevo → Security → Authorised IPs |
| disk | `docker system df`; old images (`docker image prune`), never volumes |
| certificate days | Tailscale renews by itself; `tailscale cert` problems show in `journalctl -u tailscaled` |

What it cannot see: both Oracle machines lost at once, Brevo itself down (no email can leave), or the daily limit
of 12 alert emails reached. It watches the server, not whether a particular phone shows a notification.

## Elevated `5xx`

1. Find the `requestId` of a failing request (the client's error envelope carries it) and read the
   `request.failed` log line with that id: it carries the whole cause.
2. `503` with `reason=database` is the database runbook above, not a bug.
3. A burst after a deploy: roll back the image (Cloud Run keeps the previous revision); migrations
   are additive by policy (ADR 0032), so the previous image still runs against the new schema.

## Clients stuck on `409 Conflict` for a retried request

Before Phase 22 a request in flight when the process died left its idempotency key "in progress" for
24 hours. Now a key with no outcome after 60 s is taken over by a retry of the same request. If a
client still reports this for longer than a minute, it is sending the same key with a *different*
body — a client bug.

## Outbox backlog or dead letters

`outbox_events` rows with `status = 'pending'` older than a few minutes mean the dispatcher is not
keeping up or a sink keeps failing; `failed` rows are dead letters after the configured attempts.

1. `SELECT event_type, status, count(*), min(created_at) FROM outbox_events GROUP BY 1, 2;`
2. `last_error` on failed rows names the sink's reason (never a token).
3. Push failures: check the FCM service account and quota. Dead tokens are deleted automatically.
4. Delivered events are pruned after 7 days, dead letters after 30 (Phase 21). Re-queue a dead letter
   by setting `status = 'pending', attempts = 0, available_at = now()` once the cause is fixed.

## Account deletions not happening

The five-minute maintenance pass purges accounts past their grace period. `maintenance.pass_failed`
in the logs names the reason. `PrivacyFlowTest` proves that a purge leaves no trace of the account in
any column; a purge that fails rolls back entirely and is retried on the next pass.

## Rotating a secret

| Secret | Where | Effect of rotating |
|---|---|---|
| `CIRAVA_AUTH_PEPPER` | Backend env | Outstanding sign-in codes stop working (10-minute lifetime); nothing else |
| `CIRAVA_DB_PASSWORD` | Backend env + database | Restart with the new value after changing the role's password |
| `CIRAVA_FCM_SERVICE_ACCOUNT_JSON` | Backend env | None, if the new key is for the same project |
| `ANTHROPIC_API_KEY` | Backend env | None; questions in flight fail and are shown as failures |
| `GEMINI_API_KEY` | Backend env (key from Google AI Studio) | None; questions in flight fail and are shown as failures. Delete the old key in AI Studio afterwards |
| `CIRAVA_TURN_SECRET` | Backend env + TURN server | Credentials already issued (1 h) stop working on the TURN side |
| Release keystore | The owner's custody only | Cannot be rotated for an existing Play listing without Play App Signing's key upgrade |

## Turning a provider off in an incident

Each provider is off when its setting is absent, and the app says so rather than pretending:
`CIRAVA_ASSISTANT_PROVIDER=none` (the assistant says it is not set up), removing `CIRAVA_TURN_URLS`
(calls connect only directly), `CIRAVA_PUSH_PROVIDER=none` (updates arrive when the app is opened).
