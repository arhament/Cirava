# ADR 0010 — Location permission and background strategy

**Status:** Accepted (foreground implemented in Phase 5; background deliberately not)
**Date:** 2026-09-16

## Context

A family-safety app is expected to track in the background. Cirava will need to — but
in Phase 5 there is no backend, so a background sample has no consumer: nobody could
be shown it. Collecting it would be data without purpose, and the Play disclosure,
foreground-service and OEM-restriction work that background tracking needs deserves
a phase that can measure it on hardware rather than assert it.

## Decision

1. **Manifest permissions are `ACCESS_COARSE_LOCATION` and `ACCESS_FINE_LOCATION` only.**
   Both are declared so Android 12+ offers the approximate-only choice.
   `ACCESS_BACKGROUND_LOCATION`, a foreground service and `FOREGROUND_SERVICE_LOCATION`
   are absent. Adding any of them requires revising this ADR.
2. **The request happens at the feature boundary, from a tap.** Never during onboarding
   or sign-in, never automatically, never repeated. After a result with nothing granted
   and no rationale available, the screen offers *App Settings* and not another dialog
   Android will not show.
3. **The grant is re-read on every resume and every registration**, because it changes
   behind the app's back. A `SecurityException` from the platform is reported as
   `PermissionLost`, which drops the collection mode so the screen must ask again.
   Android kills the process on runtime revocation; the next launch starts from the
   real state.
4. **Only two collection modes exist: `Idle` and `ForegroundUse`.** Collection runs only
   while the location screen is visible *and* the person has tapped Start; leaving the
   screen releases the platform listener; returning restarts it only because the
   person had started it; process death forgets the intent. No WorkManager, no alarms,
   no service — nothing that approximates background tracking indirectly.
5. **Future modes are requirements, not enum values.** Each of the following becomes a
   `CollectionMode` only with its own consumer, disclosure and verified phase:
   - *BackgroundSharing*: a backend that delivers to consenting viewers; a `location`
     foreground service with a persistent notification; `ACCESS_BACKGROUND_LOCATION`
     requested separately with in-app prominent disclosure; Play Console declaration;
     detection of MIUI autostart/battery restrictions with honest degraded states.
   - *ActiveTrip*: trip detection and an explicit start/stop; higher cadence bounded by
     the trip; battery measured before shipping.
   - *SafetyMode* / *Emergency*: explicit user action; the only modes allowed to request
     high accuracy continuously; stop conditions defined before implementation.
6. **OEM behaviour is detected and explained, never worked around.** Background
   restriction and power-save mode are read from the platform and shown as caveats.

## Consequences

- Cirava cannot yet show anyone a position — which is honest, because there is no one
  to show it to.
- The truth model already has the states the future modes will need
  (`ProviderUnavailable`, `Failed`, caveats), so adding a mode changes the engine, not
  the UI contract.
