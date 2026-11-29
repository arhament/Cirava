# Moderation runbook (owner only)

Cirava's reports are reviewed by the owner with a command on the production server. There is no moderation page,
endpoint or app screen (`docs/security/blocking-policy.md`, M1). Nothing here is deployed until the owner approves the
backend release that contains it.

## One-time setup (on the server, after the deploy is approved)

Changed 29 Nov 2026 (finding M-1): the allowlist is a **file**, not an environment variable, and the moderator is the
login that ran `sudo`, not a typed name. Install the wrapper and the file as the comments at the top of
`infra/selfhost/scripts/cirava-moderate` say: `secrets/moderators` (root-owned, one login per line, mounted read-only
at `/run/secrets/moderators`), `/usr/local/sbin/cirava-moderate` (root, 0750), and a sudoers rule per human moderator.
Each use is also in the host journal: `journalctl -t cirava-moderate`.

Limit of this protection: anybody in the `docker` group or with full sudo is root on the server and can still do
anything, including writing to the database; the wrapper makes honest use attributable, it does not stop a root user.
Keep the `docker` group and full sudo to the owner.

## Commands

All run on the server, as the owner, over SSH:

```
sudo cirava-moderate queue
sudo cirava-moderate show <report-id>
sudo cirava-moderate show <report-id> --photo        # saved to ~/cirava-evidence, 0700
sudo cirava-moderate claim <report-id>
sudo cirava-moderate decide <report-id> <decision> "<reason>" [--days N]
sudo cirava-moderate lift <account-id> "<reason>"
```

`queue` shows each report's age in days and marks reports older than 14 days **OVERDUE** (finding R-1); the server
also logs `moderation.overdue` once per maintenance pass while any exist. Nothing is deleted for being late.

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
