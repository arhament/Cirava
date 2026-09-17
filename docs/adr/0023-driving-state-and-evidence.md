# ADR 0023 — Driving state and evidence

**Status:** Accepted (implemented in Phase 9)
**Date:** 2026-09-17

## Context

"The phone is moving" and "the person is driving" are different facts. A tracking
app that collapses them invents a driver. Cirava needs a driving foundation that can
say, at any moment, what it observed, what it inferred, and what it could not know
— with no black box and no claim it cannot back.

## Decision

1. **Driving mode is started by the person.** `DrivingSession.startMode` has one
   value today, `UserStarted`. A system-suggested or system-confirmed start would be a
   different value, never folded into it, and nothing in Phase 9 activates a session
   from movement.
2. **Session state:** `Active → Completed | Abandoned`, nothing leaves a terminal
   state. "Ending" and "Preparing" are not states: nothing happens between the tap and
   the record. *Abandoned* is derived from the clock (`DrivingAbandonPolicy`, two
   hours since the last observation — start, evidence or interaction; INITIAL DEFAULT)
   and recorded once on the next evaluation, never scheduled.
3. **Evidence is the location engine's, unchanged.** `DrivingEvidence` is one
   `LocationSample` read for movement: its `capturedAt`, accuracy mode, mocked flag,
   source and platform speed. **Freshness is a function of now, never stored**: the
   same sample goes stale as the clock moves, and the read-out follows it.
4. **Movement is bucketed, not judged.** `MovementPolicy` — Stationary < 0.5 m/s,
   Low < 3 m/s, Sustained 3–8 m/s, Elevated ≥ 8 m/s (INITIAL DEFAULTS, constructor
   parameters). No limit, no law, no score.
5. **A deterministic, explainable policy** (`DrivingEvidencePolicy.assess`), in
   order: no evidence → Unknown; the *latest* sample decides what can be claimed now:
   mocked → Unknown; not Live → Unknown; no speed → Unknown; approximate → at most
   PossibleDriving; precise and fresh → Stationary/Low = NotDriving, Sustained =
   PossibleDriving, Elevated = PossibleDriving until a run of precise, unmocked Elevated
   samples with no gap over 20 s has lasted 60 s — then LikelyDriving. Every answer
   carries `EvidenceReason` codes the UI renders as sentences. A user-started session
   is reported as `UserStarted` with the evidence reasons attached; evidence never
   upgrades a claim beyond what the latest sample supports.
6. **Confidence names are the certainty**: `Unknown · NotDriving · PossibleDriving ·
   LikelyDriving · UserStarted`. There is no "confirmed".
7. **Own-record actions are subject-identity checks in `DrivingService`** — a session
   has no circle, so no circle rule applies; nobody but the subject starts or ends it.
   Cross-person visibility is the evaluator's `ViewDriving` (ADR 0025).

## What Cirava knows when it says "driving"

The read-out on the driving screen answers it: the headline is the confidence; each
reason is a fact about the latest sample or the run; the location line is the Phase 5
truth (headline, age, caveats); and one sentence states the limit — Cirava sees
anything only while it is open on that screen, and uses no motion sensors.

## Consequences

- `DrivingEvidencePolicyTest` covers every combination at its exact edges; on
  hardware `DrivingFlowTest` drives a minute at vehicle speed, then lets it go stale.
- A richer model (sensors, activity recognition) is a later phase's `DrivingStartMode`
  and policy revision, not a change to this structure.
