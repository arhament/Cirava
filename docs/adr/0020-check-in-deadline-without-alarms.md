# ADR 0020 — Check-in deadlines without alarms

**Status:** Accepted (implemented in Phase 8)
**Date:** 2026-09-16

## Context

A check-in has a deadline. The obvious implementation — an alarm that fires at that
moment — would add `AlarmManager` (or `WorkManager`, or a foreground service) for one
outcome the app cannot deliver anyway: with no backend, the only person a local alarm
could reach is the subject, on their own phone. The rules of this project forbid
scheduling machinery without a demonstrated need.

## Decision

1. **Deadlines are evaluated, never scheduled.** `SafetyService` runs
   `evaluateDeadlines()` — under its lock, idempotent — before every read the screens
   make (`visibleTo`), whenever the app returns to the foreground
   (`AppForegroundState`), and from the safety screens' one-second ticker while one
   of them is visible (the `OwnLocationPresenter` shape; the ticker runs only then).
2. **A miss found late is recorded honestly.** `SafetySession.missedObservedAt` is
   when *this device* found the deadline had passed; `endedAt` is the deadline
   itself. When the gap is material the alert screen says so: "Due at 22:00; this
   phone noticed at 07:14 (9 h 14 min later — Cirava was not open to notice sooner)."
3. **What this cannot do, said plainly.** While the app is not running, nothing on
   the phone notices a deadline; no other phone is told at any time. The settings
   screen, the start screen and every alert carry the same sentence. The thing that
   closes this gap is server-side timestamp authority plus push (ADR 0021), not an
   alarm.

## Rejected

- **Inexact alarm** to remind the subject: adds a receiver and `AlarmManager` to
  reach the one person who already knows; deferred until a backend makes the
  audience side real, when the trade-off is different.
- **WorkManager / foreground service polling:** battery cost for the same nothing.

## Consequences

- `SafetyServiceTest` proves a deadline is recorded once whether it is evaluated one
  millisecond late or nine hours late, and never twice; `SafetyFlowTest` moves a
  test clock past a deadline on hardware and watches the ticker find it.
- No new permission, receiver, service or dependency.
