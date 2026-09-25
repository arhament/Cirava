# ADR 0043 — Navigation, trips and ETA

**Status:** Accepted (implemented in Phase 14; routing and guidance EXTERNAL PROVIDER
REQUIRED — two separate credentials the owner creates, one of which must never reach the app)
**Date:** 2026-09-25

## Context

Phase 13 made the map and places production-real: one restricted Android key, one vendor
file per provider, Cirava's own markers, a camera that is a policy rather than a reflex
(ADR 0042). Phase 12 had already made other people's locations real — a server-decided,
encrypted, revocable view with unavailable members, a named-demand collection engine and a
realtime hub (ADRs 0038–0041).

Phase 14 adds the thing a family-safety product is actually asked for: *"they're on their
way, and here's when they'll arrive."* That single sentence needs a route, a live journey, an
ETA that is honest about where it came from, an arrival that is decided rather than guessed,
and — the part that decides whether any of it is trustworthy — consent that is per journey.

The audit that opened the phase established the constraint that shaped everything else:
**Google's Routes API supports IP restrictions only.** An Android application restriction
does not apply to it, so a routing key shipped in an APK is an unrestricted key in every
user's pocket. That is not a configuration detail; it dictates the architecture.

## Decisions

1. **Routing is a backend capability; guidance is an app capability.** Route planning goes
   through Cirava's own `POST /v1/routes:plan`, because the Routes key cannot be restricted
   to an Android app and therefore must never be in one. Turn-by-turn guidance uses the
   **Navigation SDK for Android 7.9.0** on the device, because guidance is a device concern
   and the SDK is served by the Android-restricted key. Two capabilities, two credentials,
   two homes: `CIRAVA_ROUTES_API_KEY` is read from the environment by the backend and is
   never a `BuildConfig` field, a manifest placeholder or a gradle property the app can see.

2. **The Navigation SDK replaces the Maps SDK in the same app.** Navigation SDK 7.9.0 ships
   `com.google.android.gms.maps.*` itself and cannot coexist with `play-services-maps`, so
   `play-services-maps` is gone and `maps-compose` builds against the SDK's own bundled Maps
   classes. It additionally requires core library desugaring in the **nio** flavor
   (`desugar_jdk_libs_nio` 2.1.5) and targetSdk ≥ 36 — both surfaced by the build itself,
   not guessed. Cirava's map layer was **not** rewritten: `GoogleMapAdapter`, `MapCamera`,
   `MapMarker`, the Compose surface and the domain above them are unchanged, which is the
   payoff of ADR 0013's one-file-per-vendor rule.

3. **The domain flow is `Place → Destination → Route → Trip → progress → ETA → arrival`,**
   each a separate type with one job, all in `shared` and all pure. `NavigationDestination`
   records where and *how it was chosen* (saved place, provider place, map point, member) and
   knows when a member's position has gone stale. `RoutePlan` is replaceable: a reroute swaps
   the route and bumps a counter while the trip, its id and its shares survive — which is the
   whole reason a trip and a route are different types.

4. **A route is never bought on a location update.** `ReroutePolicy` spends a request only on
   a *persistent* deviation (120 m sustained for 30 s), past a 2-minute cooldown, within a
   per-trip budget of 8, and never for a route younger than its max age. `TripController`
   consumes the fixes the existing engine already produces and asks for nothing else. This is
   the cost control that matters: the expensive call is the one nobody notices being made.

5. **The ETA is computed on the device and carries its provenance.** `EtaSource` is one of
   `PlannedDuration`, `LiveRoute` or `Derived`, and travels with every ETA to the wire and to
   the screen, so a viewer is never shown a derived guess as though a live route had produced
   it. An ETA is a time *and* a source together; half of one is not presentable, and the
   database enforces that as a CHECK.

6. **Arrival is a policy with hysteresis, not proximity.** `ArrivalPolicy` widens its radius
   by the fix's own accuracy, requires repeated confirmations and a stationary period, is
   sticky once arrived, and has separate driving and walking presets. Driving *past* the
   destination does not complete a trip. The Navigation SDK's own arrival is treated as one
   more witness; the trip decides.

7. **Collection is a named demand on the Phase 12 engine.** A trip asks
   `DeviceLocationRepository.requestMode("trip", …)` — the same mechanism the map ("screen")
   and the location cloud ("cloud") use — and releases it the moment the trip ends or the view
   model is cleared. **No second location service, no second listener, no second driving
   model, no second realtime stack.** The Phase 12 foreground service remains the only thing
   that collects in the background.

8. **Consent is per trip.** `TripShareGrant` is one traveller, one circle, one *trip*,
   role-blind, revocable and optionally expiring — ADR 0012's location-sharing philosophy
   applied to a journey. A `LocationShareGrant` does **not** imply it and it does not imply a
   location grant: a trip discloses a *destination*, which is strictly more than a current
   position, and someone willing to be followed to the shop on Tuesday has not agreed to be
   followed everywhere afterwards. `Action.ViewTrip`, `Basis.TripGrant` and the three trip
   denial reasons join the shared evaluator, and the golden table carries 12 trip cases the
   backend replays against its own rows.

9. **The trip resource names the trip.** `Resource.TripResource(circleId, traveller, tripId)`
   exists so the *rule* can check that the grant in hand is for the journey being asked about.
   A per-trip grant that the evaluator cannot tie to a trip id is only as strong as every
   caller that fetches one, and a caller that fetched the traveller's *other* grant would
   silently open a journey nobody shared. The golden table pins that case, and a new test
   requires every sealed `Resource` kind to have at least one case.

10. **The server stores a label, a state and an ETA — never geometry.** `trips` and
    `trip_shares` (V006) have nowhere to put a coordinate, a polyline, a waypoint or a trail,
    because the answers a viewer needs are "heading to the clinic, about twelve minutes".
    Route geometry stays on the device that planned it, so a breach of these tables cannot
    reconstruct anybody's journey. A finished trip is dropped after an hour: a trip is a live
    thing, not a record of where someone has been. Where the traveller *is* remains a separate
    question with a separate answer — the location cloud, under its own grant.

11. **Revocation is a row changing state, and it is immediate.** Withdrawing a circle ends the
    share on the server, so the very next read is denied by the evaluator rather than filtered
    by a caller that might forget; the realtime hub sends `tripEnded` so the viewer's copy
    disappears instead of freezing on a last ETA. Arrival and cancellation end every share the
    same way. `TripSharePublisher` holds the client half and is tested for the case that
    matters most: a refused share or a refused revocation is rolled back and said out loud,
    because telling someone their family can see them when nobody can is the worst outcome
    this feature has.

12. **Nothing is shared by default.** A trip's audience starts empty, is chosen per trip and is
    never inherited from the last one. A trip with no chosen circle makes no call at all.

13. **Route planning is rate-limited, cached and free of provider text.** `/v1/routes:plan` is
    authenticated, limited to 60 per account per 10 minutes, answered from a short Redis cache
    keyed by a SHA-256 of the rounded request, and returns Cirava's own `RouteReasons` rather
    than a provider message. The field mask asks for exactly four things, so Cirava is not
    billed for data it does not use.

## Consequences

- Real routes, real turn-by-turn and real ETAs are verified on the Xiaomi only with the two
  credentials the owner creates: the Android-restricted key (Maps SDK for Android + Places API
  (New) + Navigation SDK; package `com.cirava.app` plus SHA-1) and a **separate**,
  backend-only Routes key. Setup is in `infra/local/README.md`; SECURITY.md carries the
  restriction table and the rule that the Routes credential is never Android-restricted
  because it cannot be.
- Everything else is verified without either credential: the shared domain (routes, trips,
  progress, ETA, arrival, reroute, grants) as JVM tests, the trip flow and the authorization
  parity over Testcontainers, the sharing client as JVM tests, and the surfaces on the device.
- The app loses `play-services-maps` and gains the Navigation SDK's much larger surface;
  desugaring moves to the nio flavor and minSdk/targetSdk constraints tighten accordingly.
- A deployment with no Routes key plans no routes and says so (`UnconfiguredRoutesProvider`
  → `RoutingNotConfigured`); a build with no backend address shares no trips and says so
  (`UnavailableTripSharingGateway`). Neither pretends.
- Deferred with reasons: multi-stop trips, offline routing, traffic-aware re-planning beyond
  the reroute policy, journey history (deliberately absent, per decision 10) and any
  ETA-sharing outside a circle.
