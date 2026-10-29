# ADR 0048 — Safety automation actions (Phase 18, 18-E)

Status: accepted, 2026-10-29 (recovery audit).

## Context

Automations (ADR 0046) can notify, remind, create a task, announce and send a message. Phase 18 asks
for automation actions that "raise or resolve a safety state". Three candidates exist, and they are
not alike:

1. **Start a check-in** ("when I leave work, check on me until I'm home").
2. **Raise an alert** — request help, or declare a miss.
3. **Resolve an alert** ("when I get home, tell everybody I'm fine").

## Decision

**Only (1).** `AutomationAction.StartCheckIn(duration, arriveAtPlaceId?)`.

- A check-in is a *request to be watched*, with its own deadline, its own arrival ending, and the
  person's own "I'm okay". Starting one automatically adds watching; it alarms nobody unless the
  person then fails to arrive or confirm, which is exactly when they would want somebody told.
- **Never (2).** A request for help is a person's act. An alert raised by a rule is a false alarm
  waiting for its first coincidence, and a family that learns alerts are sometimes robotic stops
  trusting the real ones. A miss is *observed* (V012), never declared — by a person or a rule.
- **Never (3).** An alert has been seen by people; closing it is a human statement that somebody is
  fine. `SafetyService.onPlaceEntered` already refuses to resolve alerts on arrival for the same
  reason. A rule that resolves alerts would teach watchers that alerts evaporate.

Rules carried from the product rather than invented:

- **Only for oneself.** "A check-in is yours to start … Nobody can start one for you." The rule must
  be circle-scoped (the circle is the audience) and its subject must be its owner.
- **Authorized at execution,** as every action (ADR 0046 decision 10): the action requires
  `StartSafetySession` on that circle, asked of the evaluator by `AutomationService`, and again inside
  `SafetyService.startSession`.
- **One running check-in per person.** If one is already running when the rule fires, the rule does
  nothing and records why; it never stacks a second deadline on the first.
- **Idempotent.** The session id is derived from the execution key, so a retried execution is the
  same check-in.
- Duration within every check-in's bounds (5 minutes – 24 hours); arrival by saved-place id only, as
  the check-in form (the coordinate never leaves the phone).

## Consequences

- The phone learns of the new session through the safety wake-up and sync it already has (R1, R6).
- "Raise or resolve" in the roadmap's wording is deliberately narrowed; the roadmap is updated to
  say so rather than left implying more.
