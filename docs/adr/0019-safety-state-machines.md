# ADR 0019 — Safety state machines and authorization

**Status:** Accepted (implemented in Phase 8)
**Date:** 2026-09-16

## Context

Safety features are where a tracking app is most tempted to over-promise. Cirava's
foundation has to be explicit about what a check-in *is*, what can happen to it, who
may do each thing, and what the app can truthfully say about any of it — before any
screen exists.

## Decision

1. **Two aggregates, not three.** `SafetySession` is "check on me if I haven't
   confirmed by then": one subject, one audience circle, one deadline, an optional
   note, and a kind (`CheckIn`, or `Journey` with a typed *label* — never a place,
   coordinate or address). `SafetyAlert` is what needs attention: a missed check-in
   (a reference to the session) or a request for help. A check-in *confirmation* is
   the act that completes a session, not a record of its own.
2. **Session:** `Active → Completed | Cancelled | Missed`; every terminal state is
   final. `Missed` is *computed* by `SafetySessionPolicy.evaluate(session, now)` on
   every read (the `CircleLifecyclePolicy` shape) and *recorded* once by the service
   under its lock, with `missedObservedAt` — so a passed deadline is a fact, never
   something a timer had to fire for, and never fires twice. A late "I'm okay"
   resolves the alert the miss raised; it never rewrites the session into a
   completion that did not happen (`Missed → Completed` is refused).
3. **Alert:** `Open → Acknowledged | Resolved`, `Acknowledged → Resolved`; nothing
   leaves `Resolved`. Acknowledging is the audience's act (one per person; a repeat
   is a no-op with no event); resolving is the subject's, because nobody else can
   know they are okay. A repeated request for help while one is open returns the open
   alert rather than raising another.
4. **Authorization extends the evaluator; it does not fork it.** Six actions
   (`Start/Complete/CancelSafetySession`, `ViewSafety`, `Acknowledge/ResolveSafetyAlert`)
   on a `Resource.SafetyResource(circleId, subject)`. After the existing gate (active
   circle, active membership of the audience circle), the rules read exactly one more
   fact: whether the actor *is* the subject. Subject-only: start, complete, cancel,
   resolve (`NotTheSubject` otherwise). Audience: view, acknowledge (`CannotActOnSelf`
   for the subject). **No role is consulted on any safety path**: an owner has no more
   say over someone else's check-in than a member, and a removed member sees nothing.
5. **Records carry no position.** Where the subject is remains the location-sharing
   grant's decision (ADR 0012); the alert screen links to the map, where a position is
   visible only if the subject chose to share it.

## Consequences

- The transition tables are asserted exhaustively; `SafetyAuthorizationTest` checks
  owner, admin, member, removed, expired, invited, pending, stranger, self and
  cross-circle for every action.
- A backend enforcing the same table needs no client cooperation: the rules are pure.
