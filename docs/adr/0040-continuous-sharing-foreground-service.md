# ADR 0040 — Continuous sharing: a foreground service, no background permission

**Status:** Accepted (implemented in Phase 12; Play declaration is a launch gate). Revises ADR 0010 §1 and §4.
**Date:** 2026-09-20

## Context

ADR 0010 allowed collection only while a Cirava screen was visible and declared that
adding `ACCESS_BACKGROUND_LOCATION`, a foreground service or
`FOREGROUND_SERVICE_LOCATION` required revising it. The benchmark of Phase 12
(`docs/ops/location-provider-benchmark.md`) showed the rule Android enforces: an app
with no visible activity receives no fixes at all. "Dad · Home · updated 12 s ago"
while Dad's phone is in his pocket therefore needs one of two things, and the roadmap
demanded the decision be explicit, user-visible and Play-policy-reviewed.

## Decision

1. **The exact user action:** on the Location screen, the person turns on *"Keep sharing
   when the app is closed"*. It explains, in the same sentence, that a notification is
   shown the whole time with a Stop button, that it uses more battery, and that it ends
   on sign-out or when they stop sharing with everyone. Nothing turns it on for them —
   not joining a circle, not being granted to, not launching the app.
2. **The mechanism:** a **location foreground service** (`ContinuousSharingService`,
   `foregroundServiceType="location"`, permissions `FOREGROUND_SERVICE` and
   `FOREGROUND_SERVICE_LOCATION`), started only by that tap while the app is visible.
   The controller refuses to start it from the background before Android would. The
   service is a lifetime, not a worker: it holds the foreground state and the
   notification; collection stays in the engine under `CollectionMode.ContinuousSharing`,
   planned by `LocationPowerPolicy` (ADR 0041). `START_NOT_STICKY`: killed by the system,
   it does not come back behind the person's back.
3. **Why foreground collection is insufficient:** the benchmark's zero fixes with no
   visible activity. Why not `ACCESS_BACKGROUND_LOCATION`: it is not needed — while-in-use
   permission is enough for a service started while visible — and it would make Cirava
   the kind of app that can collect without a visible sign that it is. The manifest
   still has no background permission; the merged manifest is checked.
4. **The notification** names what is happening ("Sharing your location · with the
   people you chose, until you stop"), carries **Stop**, opens the app, is `ongoing`,
   low importance, public on the lock screen. Stop means *stop sharing*: the switches go
   off and the server withdraws the point — not merely stop the service.
5. **Stopping conditions:** Stop; the person's sharing switch; sign-out; session
   revocation (the server also drops the device's point in that commit); the last
   grant they gave ending; the process being killed. A reboot ends it (no
   `BOOT_COMPLETED`); the person turns it on again.
6. **Permission strategy** is ADR 0010's: asked at the feature boundary from a tap,
   never at onboarding, never repeated after a permanent denial.
7. **Play policy — a launch gate, not a code gate.** Before a release with this
   service: the Play Console foreground-service type declaration for `location`
   (required for Android 14+ targets), the in-app disclosure (the switch's own text), the
   privacy policy's location section, and the data-safety form. `SECURITY.md` carries the
   checklist; nothing ships to Play until it is done.

## What was tested on the Xiaomi (Android 15, HyperOS)

The service starts from the switch with the app visible, the notification appears at
once, collection continues with the app backgrounded and the screen off, Stop from the
notification ends sharing and withdraws the point, and sign-out ends it — in the device
suite's `ContinuousSharingDeviceTest`. HyperOS's own battery restrictions are documented
in TESTING.md as device setup, never worked around in code.

## Consequences

- `CollectionMode.ContinuousSharing` exists because the service exists (ADR 0010 §4).
- The engine takes named demands (screen, cloud) and runs the highest, so leaving the
  location screen no longer silences continuous sharing and continuous sharing ending
  does not cut a screen that is looking.
