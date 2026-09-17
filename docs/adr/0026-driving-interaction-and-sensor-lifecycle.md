# ADR 0026 — Driving: interaction observation and sensor lifecycle

**Status:** Accepted (implemented in Phase 9)
**Date:** 2026-09-17

## Context

Phone-use awareness during driving is the one driving feature with a clear safety
value that needs no backend. But "the phone was used" is only observable in narrow,
honest ways without an accessibility service (forbidden), usage-stats access
(invasive) or a foreground service (ADR 0024).

## Decision

1. **Two facts, no permission.** `InteractionKind.AppOpened`: Cirava itself came to
   the foreground during a session (`AppForegroundState`, certain).
   `InteractionKind.ScreenOn`: the screen turned on (`ACTION_SCREEN_ON`, a system
   broadcast that needs no permission and can only be registered at runtime), observed
   only while the process is alive — best-effort, and said so.
2. **The receiver lives exactly as long as it is collected, and only while allowed.**
   `AndroidDeviceInteractionSource.interactions()` is a `callbackFlow`: register on
   collection, unregister on cancellation. `DrivingService` collects it when a session
   starts (or re-attaches to a session that survived process death when the app comes
   to the foreground) and cancels the collector when the session ends or is abandoned
   — so registration is symmetric by construction. The collector is additionally gated
   on the `distractionAwareness` preference (`flatMapLatest` over the stored record):
   switching awareness off mid-session unregisters the receiver, switching it on
   registers it again, so "counted only when the person allows" is also "listened for
   only when the person allows". Attach and detach run only under the service mutex,
   including the foreground re-attach, so a re-attach racing a start can never leave a
   second, orphaned observer holding the receiver. A registration counter is exposed
   for tests only.
3. **No motion sensors.** No accelerometer, gyroscope or activity recognition is
   registered in Phase 9: every candidate needed either a new permission, a Play
   Services dependency, or screen-off operation that ADR 0024 rules out — for a
   signal the evidence policy could not honestly use without a foreground service.
   `DeviceInteractionSource` and `DrivingEvidence` are the seams a later phase fills.
4. **Battery**: evidence uses the Phase 5 engine's existing foreground plan; the
   screen receiver is event-driven; the only loop is the screens' one-second ticker
   while a driving screen is visible (the safety and location pattern). No polling,
   no wake locks.

## Consequences

- `AndroidDeviceInteractionSourceTest` proves on the Xiaomi that two collectors
  register two receivers and cancelling leaves none, and that `input keyevent SLEEP /
  WAKEUP` yields exactly one `ScreenOn`; `DrivingServiceTest` proves the collector
  exists exactly while a session is active, and that the preference switch stops
  counting.
- The counter is updated atomically (`MutableStateFlow.update`): two collectors on
  the default dispatcher raced a `+= 1` in the first cut and the hardware test caught it.
