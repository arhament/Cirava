# Moderation runbook (owner only)

Cirava's reports are reviewed by the owner with a command on the production server. There is no moderation page,
endpoint or app screen (`docs/security/blocking-policy.md`, M1). Nothing here is deployed until the owner approves the
backend release that contains it.

## One-time setup (on the server, after the deploy is approved)

Add to `~/cirava/selfhost/.env`, then `docker compose ... up -d` (same command as a deploy):

```
CIRAVA_MODERATORS=owner
```

Only names listed there can moderate. The name is recorded on every decision.

## Commands

All run on the server, as the owner, over SSH:

```
docker exec -e CIRAVA_MODERATOR=owner cirava-backend-1 /app/bin/backend moderate queue
docker exec -e CIRAVA_MODERATOR=owner cirava-backend-1 /app/bin/backend moderate show <report-id>
docker exec -e CIRAVA_MODERATOR=owner cirava-backend-1 /app/bin/backend moderate show <report-id> --photo /tmp/evidence.jpg
docker exec -e CIRAVA_MODERATOR=owner cirava-backend-1 /app/bin/backend moderate claim <report-id>
docker exec -e CIRAVA_MODERATOR=owner cirava-backend-1 /app/bin/backend moderate decide <report-id> <decision> "<reason>" [--days N]
docker exec -e CIRAVA_MODERATOR=owner cirava-backend-1 /app/bin/backend moderate lift <account-id> "<reason>"
```

(The path `/app/bin/backend` is the installed start script; check it once with `docker exec cirava-backend-1 ls /app/bin`.)

| Decision | Effect | Report becomes |
|---|---|---|
| `Dismiss` | Nothing happens to anyone | Dismissed |
| `Warn` | The reported person gets an email with your reason; the reporter is never named | Actioned |
| `RemovePhoto` | Their profile photo is deleted | Actioned |
| `ResetName` | Their display name is cleared | Actioned |
| `Restrict --days N` (1–90) | No new direct conversations, photo or name for N days | Actioned |
| `Suspend` | Account locked, every session signed out, sign-in refused ("This account is paused.") | Actioned |
| `Escalate` | Marked for outside help; stays open at the top of the queue | Under review |

`lift` ends a restriction or a suspension early. Every command is recorded in `moderation_actions` with your name and
reason. No decision is ever taken automatically, and the number of reports is a signal, never a verdict: `show` prints
how many reports were made about the person and by the reporter, to notice both patterns and report abuse.

## Rules for the moderator

- Read the evidence (`show`); the reporter's words are their view, not a finding.
- Write the reason as if the person will read it: for `Warn` they will.
- Danger to life: Cirava does not contact emergency services. Decide case by case (terms of use §6, owner to fill).
- Keep evidence files you save with `--photo` off shared machines and delete them when done.
- Retention: reports, evidence and decisions are deleted 180 days after a report closes; a suspension's record stays
  while the account stays suspended.
