# ADR 0018 — Notification deep links

**Status:** Accepted (implemented in Phase 7)
**Date:** 2026-09-16

## Context

A tapped notification must lead somewhere useful — and must not become a way past
the permission boundary. A notification created while someone was a member may be
tapped after they were removed, after their session expired, or on a phone that was
signed out.

## Decision

1. **Typed targets.** `NotificationTarget` — `OpenCircle(circleId)`,
   `OpenLocationSharing`, `OpenSession`, `OpenNotificationSettings` — only destinations
   that exist. `NotificationTargetCodec` is the single place a target becomes two
   intent extras and back; anything unrecognised decodes to nothing and the app opens
   normally. No route string lives in delivery code; `routeFor(target)` sits beside
   the routes in the navigation host.
2. **No trampolines.** The content intent opens `MainActivity` directly with an
   immutable `PendingIntent`; the activity is `singleTop` and receives the target in
   `onNewIntent`, hands it to `PendingTargetStore`, and strips the extras so a rotation
   cannot replay it. The intent also carries the target as its *data* URI
   (`cirava://target/<type>/<id>`): `PendingIntent` identity ignores extras and compares
   data, so two targets are never merged into one `PendingIntent` even when their
   request codes collide — a tap always opens the notification's own target. The URI
   carries nothing the extras do not.
3. **Re-authorized on tap, every time.** `NotificationTargetResolver` asks the identity
   repository for the session *now* and, for a circle, runs the same
   `PermissionEvaluator` (`ViewCircle`) every screen uses. Outcomes: `Navigate`,
   `RequiresSignIn` (the target is dropped; the auth graph is the only honest place),
   `Unavailable` (an explicit "This isn't available to you any more" screen that shows
   nothing from the circle). The in-app banner's "Open" goes through the same resolver.
4. **A target is not a token.** It carries an identifier and nothing else, so a forged
   or stale intent can at most ask the resolver a question it would refuse.

## Consequences

- Tested on the Xiaomi: a tapped circle target opens the circle while allowed and shows
  the unavailable state after removal; the production activity launched with a target
  while signed out lands on sign-in and reveals nothing.
- A future notification center reuses the same targets and resolver.
