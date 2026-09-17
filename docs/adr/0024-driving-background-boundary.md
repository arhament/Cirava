# ADR 0024 — Driving: the background and backend boundary

**Status:** Accepted (implemented in Phase 9)
**Date:** 2026-09-17

## Context

"Driving" sounds like a background feature. The obvious build — a foreground service
with `FOREGROUND_SERVICE_LOCATION`, `ACCESS_BACKGROUND_LOCATION`, activity
recognition, a motion sensor listener — would add three permissions and a persistent
notification to reach a result nobody else can yet see (there is no backend), at a
battery cost nothing yet justifies.

## Decision

1. **Driving mode observes only while the driving screen is open.** The screen is a
   location-visible screen in the existing sense (it drives the same `LocationHost` the
   map uses); leaving it stops collection, as ADR 0010 requires. Nothing runs when the
   app is closed. The UI says so in one sentence on every driving surface.
2. **No new permission, service, receiver in the manifest, alarm or dependency.**
   The only new platform touch is a dynamically registered `ACTION_SCREEN_ON/OFF`
   receiver (no permission), alive exactly while a session is observed (ADR 0026).
3. **Abandonment replaces "ending in the background".** A session nobody observed
   for two hours ends on the next evaluation (reads, foreground, the screen's ticker),
   marked *Abandoned* — Cirava stopped knowing, and says so — never "completed".
4. **What the backend must provide, not faked here:**

   | Capability | Why it cannot be local |
   |---|---|
   | "X is driving" on another phone | Remote persistence + push (`DrivingSyncGateway`, interface only, unbound) |
   | Driving state while the app is closed | A foreground service and its permissions — deferred, not silently added |
   | Passive detection (activity recognition, sensors) | `ACTIVITY_RECOGNITION` + Play Services; a future `DrivingStartMode` |
   | Server timestamp authority for sessions | Remote persistence |

5. **Nothing simulates the other side.** Grants and audiences are real domain and
   are tested through a second local account in the same repository — the Phase 7/8
   technique — and the settings screen states that no other phone is told.

## Consequences

- Driving mode is honest and cheap: the Phase 5 engine's 5-second balanced-power plan
  while the screen is open, nothing otherwise.
- The first thing a backend phase adds is the gateway binding; the second, if wanted,
  is a foreground-service mode with its own ADR.
