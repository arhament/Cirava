# Staged rollout plan (Phase 22)

A plan for the owner; nothing here has been executed (there is no Play listing and no hosted
production yet). Each stage has a gate that must hold before the next, and a way back.

| Stage | Who | Duration | Gate to advance |
|---|---|---|---|
| Internal testing | The owner and named testers (≤ 100) | 1 week | No crash in the core flows (sign-in, circles, sharing, check-in, messages, a call); backend 5xx < 0.5 % excluding `503 reason=database` drills |
| Closed testing | Invited families | 2 weeks | Crash-free users ≥ 99.5 %, ANR rate < 0.3 %; no safety alert that failed to reach its circle (outbox dead letters for `SafetyAlert` = 0) |
| Open testing | Anyone opting in | 2 weeks | Same, at the larger audience; load within the tested baseline (`docs/ops/load-baseline.md`) |
| Production | 5 % → 20 % → 50 % → 100 % | ≥ 2 days per step | Same gates per step |

## Before the first stage

- A signed bundle from the owner's upload key (`docs/store/play-readiness.md`).
- The hosted backend with HTTPS, push and email configured; a restore drill run against it with the
  corrected procedure (`docs/ops/runbooks.md`).
- The release build exercised on a phone; `releaseCheck` is the local stand-in.
- Providers that cost money (assistant, TURN, SMS) **off** until the owner turns each on deliberately.

## Going back

- **App:** halt the staged rollout in Play Console. A release cannot be withdrawn from phones that
  already updated, so every backend change stays compatible with the previous app version (the `/v1`
  contract is additive only).
- **Backend:** route traffic to the previous Cloud Run revision. Migrations are additive, so the
  previous image runs against the new schema.
- **A feature:** turn its provider off (runbooks, last section); the app says it is unavailable.
