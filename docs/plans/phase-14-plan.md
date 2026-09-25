# Phase 14 — Navigation, trips and ETA: audit and plan

Baseline `195808f` (Phase 13 + live gate), working tree clean. Audited 2026-09-25.

## 1. Current map / navigation foundation

| Piece | State | Where |
|---|---|---|
| Map rendering | Maps Compose 8.3.1; **one** vendor file; Cirava draws every marker with `MarkerComposable`; `onMapLoaded` reported into state; tiles verified on hardware with a real key | `features/map/GoogleMapAdapter.kt` |
| Camera | `CameraMode` (Follow / FitAll / Focus / Manual) → `MapCameraPolicy` → `CameraTarget` (Point / Bounds / Keep). Manual is never overridden by data — proven by a real-gesture device test | `domain/map/MapCamera.kt` |
| Map state | `MapStateAssembler` (pure): scope, markers, hidden people with reasons, confirmation note, camera, mapLoaded | `features/map/MapStateAssembler.kt` |
| Places | Places SDK (New) 5.3.0 behind `PlaceSearchDataSource`; four-field mask; session tokens; live-verified | `data/place/search/GooglePlacesDataSource.kt` |
| Navigation / routing | **None.** No route, trip, ETA or polyline code exists anywhere | — |

## 2. Existing reusable components (Phase 14 consumes, never re-creates)

- **Live location:** `DeviceLocationRepository` (named demands: `requestMode("screen"|"cloud", mode)`), `LocationCloudService` (publish/view loops), `ContinuousSharingService` (user-started FGS, notification, Stop). A trip adds a *named demand*, not a second service or listener.
- **Others' locations:** `RemoteLocationRepository` = `MemberLocationSource`, server-decided, encrypted, revocation-aware.
- **Authorization:** `Action` enum + `AuthorizationContext` + grant-shaped consent (`LocationShareGrant`, `DrivingShareGrant`) evaluated by the shared `PermissionEvaluator`, with a backend parity test over DB rows. A trip share is the same shape.
- **Driving:** `DrivingSession` (id, subject, `DrivingStartMode`, `DrivingSessionState`, evidence, interactions) — already models "a user-started or detected drive". Phase 14 must **not** invent a second one.
- **Freshness:** `FreshnessPolicy` (Live/Recent/Aging/Stale) and `LocationPresentationModel` — ETA freshness reuses this vocabulary.
- **Backend:** transactional outbox (`append(tx, aggregateType, aggregateId, eventType, payloadJson)`), `RealtimeHub` (WebSocket `/v1/realtime`, per-recipient fan-out, Redis bridge, `poll` mode), `RateLimitPolicy`/`RateLimiter`, `CircleAuthority`, Flyway (V001–V005), PostGIS.
- **Places as destinations:** `Place` (+`PlaceKind`, `providerRef`) and `PlaceDetails` already carry name + coordinate + address.

## 3. Current Google API configuration (measured, not assumed)

- Project `121296987361`; billing enabled; **Maps SDK for Android** and **Places API (New)** enabled and working.
- **Routes API is NOT enabled** — `POST routes.googleapis.com/directions/v2:computeRoutes` returns `403 PERMISSION_DENIED`: *"Routes API has not been used in project 121296987361 before or it is disabled."* Owner-run step.
- The key in `local.properties` still has **no application restriction** (a plain `places:searchText` curl from a PC returns results). Open item from the Phase 13 gate.

## 4. Routes API feasibility

Fits this phase exactly: `ComputeRoutes` returns duration, `distanceMeters` and an encoded polyline under a **required** field mask, so cost is bounded by what we ask for. No SDK, no new Android dependency, no Kotlin-metadata risk.

**But it cannot be called from the client.** Google's current guidance (api-security-best-practices, fetched today): Android app restrictions apply **only** to the Android SDKs; web service APIs such as Routes support **IP restrictions only**, and *"for safe mobile usage, use a secure proxy server"*. Calling Routes from the app would need an effectively unrestricted key shipped in the APK — the same exposure we already have as an open finding, multiplied.

## 5. Navigation SDK feasibility

Latest is 6.3.3 on Google's Maven. It would bring: an embedded navigation UI and navigator lifecycle, a separate **Navigation Request SKU** priced in the Enterprise category with a much smaller free cap than Routes Essentials, a large transitive surface, and a Kotlin-metadata compatibility question against the AGP-bundled 2.2 compiler (the same constraint that pins `maps-compose` to 8.3.1). Nothing in Phase 14's objective list (preview, distance, duration, ETA, trip lifecycle, progress, arrival, reroute) requires turn-by-turn guidance.

## 6. Cost implications

- Routes Essentials has a monthly free-usage cap; Navigation Requests are billed on a separate, smaller-cap Enterprise SKU. One route preview = one Routes request; a reroute = another. A per-GPS-frame reroute would be ruinous, which is why the reroute policy is a tested domain object, not UI code.
- A **server-side** proxy additionally allows one cache, one dedup, one cooldown and one request counter for all clients — none of which is enforceable in an app the user controls.

## 7. Recommended Phase 14 boundary

1. **Routes API, called from the Cirava backend** (`POST /v1/routes:plan`), key held server-side as `CIRAVA_ROUTES_API_KEY`, strict field mask, dedup + short-lived cache + per-account rate limit + a request counter. The client never sees a routing key.
2. **Navigation SDK deferred** to its own milestone, with the reasons above recorded in the ADR. Phase 14 ships route preview, trips, live progress, ETA and arrival — and **no** turn-by-turn, fake or otherwise.
3. **Trips are Cirava's domain**, in `shared`, so the app and the backend agree on state and transitions.
4. **Trip sharing** is an explicit per-trip decision, circle-scoped, revocable, expiry-aware — a new `Action.ViewTrip` plus a grant-shaped object, evaluated by the existing evaluator. Circle membership alone reveals nothing, and a location grant does **not** imply a trip grant (a trip discloses the destination, which is strictly more than a current position).
5. **No second location service, no second driving model, no second realtime stack.**

## 8. Checkpoint A plan (this checkpoint)

New, in `shared/.../domain/navigation/` — pure, tested, no Android and no Google types:

| File | Contents |
|---|---|
| `Destination.kt` | `NavigationDestination` (Cirava id, label, coordinate, optional address, `DestinationSource`: SavedPlace / ProviderPlace / MapPoint / Member / Event) + normalisation from `Place` and `PlaceDetails` |
| `RoutePlan.kt` | `TravelMode`, `RouteLeg`-free `RoutePlan` (id, origin, destination, mode, distanceMeters, duration, polyline, label, computedAt), `RouteAlternatives`, `RouteOutcome`/`RouteError` |
| `Polyline.kt` | Google's encoded-polyline codec (decode + encode), pure and property-tested — needed for route-aware progress |
| `Trip.kt` | `TripId`, `TripState` (Planned → Started → Active → Arriving → Completed; terminal Cancelled / Abandoned / Failed), `TripTransitions` exhaustive table in the `MembershipTransitions` style, `Trip` |
| `TripProgress.kt` | Route-aware progress: nearest point on the polyline, distance remaining **along the route**, travelled fraction, off-route metres |
| `Eta.kt` | `EtaSnapshot` (arrivalAt, computedAt, source: PlannedDuration / LiveRoute / Derived) with freshness from the existing `FreshnessPolicy` vocabulary, so a stale ETA can never read as current |
| `ArrivalPolicy.kt` | `ArrivalState` (Approaching / Arrived / Uncertain) with hysteresis: accuracy-aware radius, consecutive confirmations, stationary requirement, and no re-fire once arrived |
| `ReroutePolicy.kt` | Deviation threshold, cooldown, minimum travel-time change, destination-changed override; a jitter sequence around the threshold must yield **one** reroute |
| `RoutePlanningGateway.kt` | The domain boundary: `suspend fun plan(RouteRequest): RouteOutcome`; `UnavailableRoutePlanningGateway` for builds without a backend |

Tests alongside each. Checkpoint A ends with `:shared:test` green and no other module touched.

Later checkpoints: **B** backend `/v1/routes:plan` + Routes adapter + route preview UI and map overlay; **C** trip lifecycle, progress, ETA, arrival, reroute wiring to the live engine; **D** trip sharing (`Action.ViewTrip`, migration V006, realtime events, privacy); **E** device gate, suites, docs, ADR 0043.

## Outcome (2026-09-25)

The Navigation-SDK decision was **reversed** by the owner mid-phase: guidance is in scope, so
the phase delivered both halves — routing on the server (because a Routes key cannot be
Android-restricted) and Navigation SDK 7.9.0 on the device. ADR 0043 records the reasoning;
`docs/ROADMAP.md` §14 records what was and was not built.

Corrections the suites forced, worth keeping as a record of what "tested" bought:

- **A trip could be started but never ended.** `TripService` accepted the device's `startedAt`
  without checking it against the server clock, so a start in the future made `ended_at >=
  started_at` unsatisfiable: every arrival returned 500. Now refused at the door (±5 min skew,
  24 h age) and an end is recorded as `max(now, startedAt)`, so an ending can never fail.
- **Three table CHECKs had no service-side twin** (an ETA without its `computedAt`, and the
  remaining-time/-distance bounds), so a malformed report surfaced as "something went wrong on
  our side" instead of a 400 naming the fault. Both are now pinned by
  `a malformed report is refused as a bad request, never as a server error`.
- **Two pins needed updating, not deleting**: `MigrationsTest` counted five migrations, and V006
  is the sixth.
- Two of my own test bugs, recorded because they will recur: the backend's `MutableClock` is
  **frozen**, so an expiry test must `advance()` rather than `Thread.sleep()`; and the domain's
  transition table has no `Started → Completed` edge, deliberately.

**Deferred with reasons:** turn-by-turn / Navigation SDK (cost + scope, above); Route Matrix (no multi-origin requirement); traffic-aware live rerouting beyond the policy (needs the Routes API enabled and real traffic observation first); travel history UI, geofence automation, planner/event navigation, AI routing (§29).
