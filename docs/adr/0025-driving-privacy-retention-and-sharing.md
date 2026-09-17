# ADR 0025 — Driving privacy, retention and sharing

**Status:** Accepted (implemented in Phase 9)
**Date:** 2026-09-17

## Context

A driving log is a route; a route is a life. Driving analytics become surveillance by
accumulation. Cirava's driving record must be unable to become that.

## Decision

1. **A session is a summary, structurally.** `DrivingSession` holds counts and a peak
   bucket (`EvidenceSummary`: samples, usable samples, moving seconds, peak
   `MovementLevel`, last-evidence instant) and interaction counts
   (`InteractionSummary`: app opened, screen on). The model has **no field** for a
   coordinate, a speed value, a bearing, a route or a sample list; the codec cannot
   carry one. The in-memory evidence window (five minutes) exists only while a
   session is observed and is cleared when it ends.
2. **Minimum retention**: the active session and ended ones for 7 days, at most 20
   (`DrivingRetentionPolicy`, INITIAL DEFAULTS), applied on load and write. No
   history screen beyond "Recent"; no export. The evidence summary is folded into the
   session in memory on every fix and **persisted at most every 30 seconds**
   (`DrivingService.EVIDENCE_FLUSH_INTERVAL`), on leaving the foreground, and in the
   same write as the end or abandonment; every read overlays the unflushed summary, so
   the screen is never behind and a keystore write per fix is never made.
3. **Encrypted like everything sensitive**: `KeystoreDrivingRepository` — own alias
   `cirava.driving.v1`, versioned `StoredDrivingCodec`, atomic writes, fail-closed
   corruption with an explicit UI state and reset (ADR 0015 shape).
4. **Sharing is a circle-scoped grant, consent-gated like location.**
   `DrivingShareGrant(granter, circle, expiresAt?)` — "the active members of this circle
   may see that I am driving". One effective grant per person (choosing another circle
   revokes the first), revocable, optionally expiring. `Action.ViewDriving` is decided
   by the evaluator on that grant alone: the target's grant for this circle, effective
   now, both people active members of an active circle. **No role is read**; an owner
   without a grant is a member without one. A driving grant never unlocks location and
   a location grant never unlocks driving — two facts, two consents.
5. **Notifications say the fact and the circle, nothing else.** "Someone started /
   ended driving mode · In Family." No duration, no speed, no place; public text
   "Driving activity in one of your circles"; routine priority on the *Circle activity*
   channel, behind its own `drivingEnabled` switch; the subject never hears about
   their own session; an abandoned session announces nothing.
6. **Phone-use awareness counts, never content.** `AppOpened` (certain) and `ScreenOn`
   (best-effort while the process lives) are counted only while a session is active
   and the person's `distractionAwareness` preference allows; the UI always qualifies
   the number with "observed while Cirava was running" and never a legal or moral
   conclusion.
7. **Logging**: identifiers and reason codes only, as in Phase 7; no sample, speed,
   position or notification text is ever rendered into a log.

## Consequences

- `StoredDrivingCodecTest` asserts the layout carries no position and that a full
  record stays under a few hundred bytes; `DrivingAuthorizationTest` covers the grant
  matrix and the two-consents separation.
