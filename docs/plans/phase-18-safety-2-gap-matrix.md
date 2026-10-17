# Phase 18 — Safety 2.0: gap matrix

Taken from the repository at `6d83538`. The roadmap's Phase 18 entry predates Phases 8, 14 and 17 and
overstates what is missing; this is what the code actually contains.

## 1. Already built, and **not** to be rebuilt

| Capability | Where | Evidence |
|---|---|---|
| Check-in sessions | `SafetySessionKind.CheckIn`, V012 `safety_sessions` | states Active/Completed/Cancelled/Missed, `expected_until` deadline |
| **SOS / request help** | `SafetyService.requestHelp` → `raiseAlert` | `SafetyAlertCause.HelpRequested`, V012 `safety_alerts` |
| SOS is hard to hit by accident | `AskForHelpDialog` | audience chosen, then confirmed — a two-step, not a stray tap |
| Urgent delivery | `SafetyEventAdapter` → `EventPriority.Urgent` | `NotificationTarget.OpenSafetyAlert` |
| Missed-deadline detection | `SafetyService.runUpkeep` | server-side sweep, wired into the maintenance pass (`Application.kt:286`) |
| Acknowledge / resolve | `acknowledge`, `resolveAlert` | `ConfirmedOkay` / `Withdrawn`, `safety_acknowledgements` |
| Delivery record | V012 `safety_deliveries` | per-recipient status, so "notified" is evidenced rather than assumed |
| Audience from rows | `SafetyService.audience` | active memberships only, never a client-supplied list |
| Authorization at execution | `CircleAuthority.context` per call | the directive's recheck requirement already holds |
| Retention | `deleteSessionsEndedBefore`, `deleteAlertsResolvedBefore` | |

**The roadmap is stale, not the code.** "Geofence-based arrival for check-ins" and "the
emergency-contact model" are the real Phase 18 items; check-ins and SOS are not.

## 2. Genuine gaps

| # | Gap | Status | Depends on |
|---|---|---|---|
| **18-A** | A `Journey` session carries a *label*, not a trip. No link to the Phase 14 Trip, so no expected arrival, no ETA, no missed-arrival. | **missing** | Trip (built), ETA (built) |
| **18-B** | Nothing completes a check-in when the person actually arrives. The Phase 17 producer now emits `PlaceEntered`; no safety consumer exists. | **missing** | fact pipeline (built, `6d83538`) |
| **18-C** | Emergency contacts: 0 files in `src/main`. No model, no table, no routes, no escalation beyond the circle. | **missing** | — |
| **18-D** | Route deviation: 0 files. No comparison of position to route geometry. | **missing** | 18-A, route geometry (built) |
| **18-E** | No automation action can raise or resolve a safety state. Actions are Notify / NotifyCircle / RemindMe / CreateTask / Announce / SendMessage. | **missing** | automation (built) |

## 3. Sequence, and why

**18-B first.** Smallest, and it consumes the producer finished at `6d83538` — a consumer for a
producer that currently has one, which is the opposite of this project's recurring defect and worth
closing while the pipeline is fresh.

**18-A second.** It is the spine: expected arrival, missed arrival and route deviation all hang off a
safety session that knows which trip it is watching. Doing it before 18-D avoids inventing a second
notion of "where they were going".

**18-C third.** Self-contained, and the escalation target the others eventually need.

**18-D fourth.** Hardest, and needs 18-A's trip link to have any route to compare against.

**18-E last**, because it is a small addition once the states it would drive exist.

## 4. Rules carried from existing code, not invented here

- The audience is derived from active memberships inside the transaction. A client never names who is
  told.
- A delivery is recorded per recipient. Nothing may report "your contacts were notified" from the
  mere act of sending; `safety_deliveries` is what makes that statement checkable, and an offline
  phone or an unavailable push service is a real outcome rather than an assumed success.
- A missed observation is stamped when it is *observed*, never backdated to the deadline — V012
  enforces `missed_observed_at >= expected_until`. A phone that was off does not make the observation
  retroactive.
- Hysteresis and accuracy refusal are already settled for places (`PlaceGeofencePolicy`: 120 m in,
  220 m out, refuse a fix whose accuracy exceeds the band). Route deviation reuses that shape rather
  than inventing a second set of thresholds.
