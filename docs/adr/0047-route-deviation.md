# ADR 0047 — Route deviation on a watched journey (Phase 18, 18-D)

Status: accepted, 2026-10-29 (recovery audit).

## Context

Phase 18 asks for "trip monitoring with deviation and escalation". Two things already exist:

- **Rerouting** (`ReroutePolicy`, ADR 0043): when a trip leaves its current route by 120 m for long
  enough, the trip asks for a new route. That is navigation helping somebody who took a different
  turn, and it is right to keep doing it.
- **Watched trips** (18-A, recovery audit): a Journey check-in that ends when the trip arrives, and
  raises `MissedCheckIn` if the deadline passes first.

"Off the current route" cannot be the safety signal: every reroute resets it to zero, so a person
driven somewhere they did not intend to go would look on-route after each recalculation.

## Decision

1. **Measured against the route as it was when the person asked to be watched.** The phone keeps
   that route's shape for the life of the watch. Reroutes still happen for navigation; they do not
   move the reference.
2. **On the phone, never on the server.** The comparison needs the position and the route, both of
   which stay on the device (ADR 0009, 0043: the circle sees destination and ETA, not the route). The
   only thing that leaves the phone is the fact: an alert with cause `RouteDeviation`, naming the
   session, with no coordinate.
3. **Thresholds, sharing the geofence's shape** (`RouteDeviationPolicy`, initial defaults subject to
   UX validation): more than **500 m** from the reference route, held for **5 minutes**, with every
   fix in that span **at least as accurate as 100 m** (a coarse fix is neither evidence of deviating
   nor of returning). Coming back within **300 m** ends the episode. Far wider than reroute's 120 m,
   because a detour round roadworks is not an emergency and a family taught to ignore false alarms
   ignores the real one.
4. **What it raises.** One alert per watched session (`RouteDeviation(sessionId)`), to the same
   circle, at **Important** priority — not Urgent, which stays reserved for a person asking for help
   or failing to check in. The subject is told on their own phone at the same time and can resolve it
   ("I'm okay"), which the circle sees.
5. **It does not end the check-in.** Arriving still completes it; the deadline still applies. A
   deviation is information, not a verdict.
6. **Emergency contacts** are treated as for a missed check-in: told unless they declined.

## Consequences

- New alert cause end to end: domain, wire, database (V020), notifications, the stored codec.
- A deviation is only as good as the reference route. A trip planned before the watch started and
  rerouted many times may legitimately diverge; the 500 m / 5 min thresholds are the guard.
- No deviation is evaluated when the phone has no fix or only coarse fixes. Absence of evidence is
  not reported as either.
