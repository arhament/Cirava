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
sudo cirava-moderate decide <report-id> <decision> "<reason>" [--days N] [--note "<private>"] [--no-notify "<why>"]
sudo cirava-moderate lift <account-id> "<reason>" [--note "<private>"] [--no-notify "<why>"]
sudo cirava-moderate contact <report-id> "<reason>"   # the reporter's email, for a danger case (needs the new wrapper)
```

`queue` shows each report's age in days and marks reports older than 14 days **OVERDUE**. The 14 days are a review
target, not a deadline (owner, 29 Nov 2026). While any report is overdue the server logs `moderation.overdue` and emails
the owner at `CIRAVA_CONTACT_EMAIL` at most once a day (counts only, never contents). Nothing is deleted for being late.

**Notices (owner R-4).** Every decision that changes an account (Warn, RemovePhoto, ResetName, Restrict, Suspend, and
lifting a restriction or suspension) emails the person at their verified address: what happened, your *reason*, and
how to appeal (reply within 30 days). Never the reporter, the evidence or your note. Dismiss, Escalate and Claim email
nobody. `--no-notify "<why>"` skips the email only with a written reason (someone could be put at risk, or a review is
still going on); the reason is recorded. Each record says `Sent`, `Failed` (logged as `moderation.notice_failed`;
follow up by hand) or `Skipped`.

**Reason and note.** The *reason* is what the person reads, in the email and in their data download (owner R-3): write
it for them. `--note` is for you only; it is never emailed or exported.

| Decision | Effect | Report becomes |
|---|---|---|
| `Dismiss` | Nothing happens to anyone | Dismissed |
| `Warn` | A warning; the person is emailed with your reason | Actioned |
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
- Danger (terms of use section 9): where a report suggests someone is in immediate danger, reply to the reporter with
  information about contacting emergency services. `contact <report-id> "<reason>"` prints the reporter's verified
  email, only for an open report and only with a reason; it is recorded as `ContactViewed` (never exported, and the
  reported person learns nothing). Write from the contact address, never mention the reported person's details.
  Cirava contacts the authorities itself only where the law requires it.
- Keep evidence files you save with `--photo` off shared machines and delete them when done.
- Retention: reports, evidence and decisions are deleted 180 days after a report closes; a suspension's record stays
  while the account stays suspended.
