# ADR 0016 — Notification policy and priority

**Status:** Accepted (implemented in Phase 7; remote delivery BACKEND REQUIRED)
**Date:** 2026-09-16

## Context

Cirava will eventually have many things it *could* say — circle changes, sharing
changes, places, safety, trips, security. The incumbent's notification fatigue is
part of why people resent it. The system that decides what is worth a person's
attention must exist before the safety features that will stress it.

## Decision

1. **An event is not a notification.** `CiravaEvent` (typed `EventKind`, category,
   product priority, recipient, actor, circle) is a fact addressed to one person and
   is immutable: a later change is a new event. `Notification` is a separate value —
   the decision to communicate an event, rendered as lock-screen-safe text with a
   typed target.
2. **Only real producers.** `CircleEventAdapter` turns the circle audit events the
   services already emit into recipient-addressed events under explicit addressing
   rules (the actor never hears about their own action; managers hear who joined or
   left; the affected person hears about their own role, ownership, removal or
   sharing; circle-level endings reach every member once). The identity repository's
   `Authenticated → Expired | Revoked` transition is the only security event. Nothing
   speculative — no safety, travel, place or system events exist yet.
3. **Authorization comes first.** Every circle event enters the pipeline only after
   the service that produced it was authorized; the adapter re-reads memberships
   after the change so a removed member is not addressed by later events. The client
   pipeline is a view; the backend will validate sensitive operations independently.
4. **Product priority, not Android importance.** `Informational · Normal · Important`;
   `Urgent` arrives with the safety phase and its bypass rules. Channels are chosen at
   delivery from priority and category: *Circle activity* (DEFAULT), *Important
   changes* (HIGH), *Security* (HIGH, separate so it cannot be muted with the rest).
   Three channels for three meanings; never one per event.
5. **A pure policy with named reasons.** `NotificationPolicy.decide(event, context)` is
   deterministic and ordered by the product's order of respect: the person's category
   switch → never twice (dedup key = kind + circle + recipient + actor, 10-minute
   window) → the person is already looking (in-app line; a security notice is not
   repeated on the auth screen) → quiet hours (deferred in memory, flushed on the next
   evaluation or when the app returns to the foreground — never an alarm) → the
   attention budget (5 routine notifications per circle per rolling hour, folded into
   the group summary rather than dropped; Important and Security bypass) → deliver,
   grouped per circle. Every outcome carries a `DecisionReason`; the last 50 decisions
   are kept in memory for diagnostics as codes and identifiers only.
6. **Preferences are few and real.** One switch per producing category (circle,
   location sharing), quiet hours (days, start, end, evaluated in the phone's zone at
   decision time — read through `ZoneSource` on every decision, never captured at
   process start, so a person who changes zones with the app in memory is judged in
   the zone they are in), and the platform permission state. Security has no switch.
   A group summary counts what the budget window holds, not a lifetime total.
7. **Local delivery only.** `AndroidNotificationDelivery` is the one platform
   implementation. `RemotePushDelivery` is an interface (a flow of remote events into
   the same pipeline) with no implementation, no FCM, no dependency. Nothing polls;
   nothing schedules; `AppForegroundState` is written by the activity.
8. **POST_NOTIFICATIONS** is requested from the Notifications settings screen or an
   in-app banner, never at launch or during onboarding; a permanent denial routes to
   Android's settings.

## INITIAL POLICY DEFAULTS — SUBJECT TO TELEMETRY / UX VALIDATION

Dedup window 10 min; budget 5 per circle per hour; quiet hours default 22:00–07:00
(off until enabled). None is measured; each is a constructor parameter.

## Consequences

- With one local account, by-hand use produces almost no notifications (a person's
  own actions never address them). Hardware verification seeds a second actor
  through the real services and observes the real `NotificationManager`.
- Anomaly detection ("hasn't arrived by 8:30") and safety bypasses plug into
  `evaluate()` as new `EventKind`s with a policy revision, not a new pipeline.
