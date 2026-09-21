# Phase 13 — Production maps and places: audit and plan

Baseline `957c144` (Phase 12), working tree clean. Audited on 2026-09-20.

## 1. Current-state findings

Phase 6 (ADRs 0013–0015) already built most of what the Phase 13 brief describes, and it
was built the right way round: the domain owns the semantics, one file owns the vendor.

| Area | State | Where |
|---|---|---|
| Google Maps rendering | **Implemented** — Maps Compose 8.3.1 (`play-services-maps` 20.0.0), one vendor file, platform "my location" layer off, Cirava draws every marker | `features/map/GoogleMapAdapter.kt` |
| API-key boundary | **Implemented** — `MAPS_API_KEY` in git-ignored `local.properties` → manifest placeholder → `com.google.android.geo.API_KEY`; presence checked at runtime, value never read into a long-lived variable or logged; absent → `MapAvailability.NotConfigured` and the SDK is never initialised | `app/build.gradle.kts`, `data/map/ManifestMapConfiguration.kt` |
| Map domain model | **Implemented** — `MapMarker` (kind, coordinate, freshness, accuracy radius/mode, last-known, accessible description), `MapViewport`, `MemberLocation` (with the evaluator's `Decision`), pure `MapPresenter` | `domain/map/` |
| Authorised member markers | **Implemented** — `MapPresenter.memberMarker` draws only `Decision.Allowed` + coordinate + non-stale; the Phase 12 `RemoteLocationRepository` is the production `MemberLocationSource` (server-decided, encrypted account-scoped cache, revoked member dropped from `visible` and blocked from re-appearing until a snapshot) | `MapPresenter`, `data/location/cloud/RemoteLocationRepository.kt` |
| Camera | **Partly** — follow-until-gesture, Recenter; initial viewport own → first place → world. No fit-to-members, no member focus, no bounds camera, no "map loaded" state | `MapViewModel`, `GoogleMapAdapter` |
| Map screen states | **Partly** — NotConfigured, own-location remediations, selected marker card, accessible marker list. No circle scope, no "some members unavailable", no stale/not-sharing/network-problem representation, and the copy still says "none can yet, because there is no Cirava service" (false since Phase 12) | `features/map/MapScreen.kt` |
| Saved places | **Implemented** — `Place` (private, owner-only, Keystore AES-GCM, versioned binary codec, fail-closed), `PlaceService`, list/detail/create/rename/move/delete screens, verified on hardware | `domain/place`, `data/place`, `features/place` |
| Place kinds (Home/School/Work) | **Missing** — `Place` has a free name only | — |
| Places search contract | **Implemented, vendor-neutral, tested** — `PlaceSearchDataSource`, `PlaceSearchQuery` (bias coarsened to ~1 km), `PlaceSearchResult`, `PlaceDetails` (exactly id/name/location/address/attributions), `PlaceSearchError`, session token; `PlaceSearchCoordinator` = the cost policy (300 ms debounce, ≥3 chars, cancellation, dedup, one session per search, details once, session dropped) | `shared/.../domain/place/search`, `domain/place/search/PlaceSearchCoordinator.kt` |
| Places provider | **Missing** — production binds `UnavailablePlaceSearchDataSource`; no Places SDK dependency; no search UI (the coordinator is not wired to any screen) | `di/MapModule.kt` |
| Member labels | Account ids everywhere in the app (no profile/display-name model exists) | all features |
| Real key | **Absent** — `local.properties` has no `MAPS_API_KEY`; tiles have never rendered on the Xiaomi | — |

Versions checked against Google's Maven on 2026-09-20: Places SDK for Android latest is
**5.3.0** (declares `kotlin-stdlib` 2.3.0 — readable by the AGP-bundled Kotlin 2.2.10
compiler, and the app already resolves stdlib 2.3.21 through Compose; pulls
`play-services-maps` 17.0.0 ≤ our 20.0.0, `play-services-location` 21.0.1 ≤ our 21.4.0).
`maps-compose` stays at 8.3.1 (8.4+ needs Kotlin 2.4 metadata, ADR 0013).

## 2. Risks

- **No key.** Every canvas, tile, marker-on-canvas and provider-search validation on the
  phone depends on a restricted key the owner must create. The code must stay honest and
  testable without one, and the report must say exactly what was and was not seen.
- **Places SDK weight.** 5.3.0 brings AppCompat, Glide, Volley, okhttp 2.7.2, Guava. R8
  handles it in release; the debug APK grows. Accepted in ADR 0014.
- **Cost.** Autocomplete + details are billed per request and per field. The coordinator
  already bounds this; the adapter must use its session token and the four-field mask and
  nothing else, and nothing may search in the background.
- **Privacy on the canvas.** A stale reading must not be drawn as a position; a revoked
  member must vanish; the search bias must stay coarsened; no coordinate may be logged.
- **Camera fights.** Fit-to-members and member focus must not override a person exploring
  the map.
- **Attribution.** Places data shown off a Google map needs the Google attribution.

## 3. Reusable as-is

`GoogleMapAdapter` (extended, not replaced), `MapPresenter`, `MapMarker`, `MapViewport`,
`ManifestMapConfiguration`, `MapConfiguration`, `RemoteLocationRepository` (member
locations, unavailable members, confirmation problems), `PlaceService`, `PlaceRepository`,
`KeystorePlaceRepository`, `PlaceSearchCoordinator` and the whole search contract,
`CircleRepository.observeCirclesFor`, `LocationSharingSettings`/`LocationCloudService`
publication state, the design components (`CiravaStateContainer`, `EmptyState`,
`DegradedBanner`), `OwnLocationPresenter`.

## 4. Required changes

**Needs modification**
- `Place` (+`kind`, +`providerRef`, `PlaceSource.GooglePlace`), `PlaceService` (one Home /
  School / Work per owner, kind changes, provider-sourced creation), `StoredPlacesCodec`
  (layout v2, reads v1), `PlaceRepository` unchanged.
- `MapPresenter`: also lists people who are *not* drawn and why (stale, not sharing,
  never published, revoked) so the screen can say so; member marker rule unchanged.
- `MapViewModel`/`MapHost`/`MapScreenState`: circle scope, hidden members, sharing state,
  confirmation problem, camera intents (fit all / focus member / follow / manual), map
  loaded flag.
- `GoogleMapAdapter`: Cirava-drawn markers (`MarkerComposable`), bounds camera, map-loaded
  callback; still the only vendor file for Maps.
- `MapScreen`: new layout and states (§8 of the brief).
- `MapModule`: bind the Google Places adapter when the key is present, else Unavailable.
- Places list/detail screens: kinds, search entry, attribution; `PlaceCopy`.
- Navigation: a place-search route; the map's "Search" entry.
- Manifest/R8: nothing beyond the dependency's own consumer rules (verified in the release build).

**Genuinely new**
- `PlaceKind`, `PlaceRules` (shared, pure, tested).
- `MapCameraPolicy` + `CameraIntent` (domain/map, pure, tested).
- `data/place/search/GooglePlacesDataSource.kt` — the one file importing the Places SDK;
  four-field mask, session token mapping, error classification, key read from the
  manifest at first use, nothing logged.
- `PlaceSearchViewModel` + `PlaceSearchScreen` over the existing coordinator.
- `PlaceSearchCoordinatorTest` additions where behaviour changes (none planned).
- ADR 0042; SECURITY/TESTING/ARCHITECTURE/PRODUCT/ROADMAP updates; `infra`/dev setup
  doc for the key and Google Cloud configuration.

**Deliberately deferred (with the reason)**
- Turn-by-turn, Navigation SDK, routing, ETA, trips, planner, geofence engine, arrival
  workflows, AI, events, history UI, layers/traffic/satellite/Street View/offline — later
  phases per the brief's §21 (its §1 sentence asking for navigation/planner/AI is read as
  superseded by §21; nothing of that kind is built here).
- Circle-shared / server-synced saved places: needs a grant-shaped consent object,
  server storage, audit and deletion semantics (ADR 0015 §consequences). No backend
  change in this phase — PostGIS already holds the only server-side geography, and no
  new durable data is justified by a map.
- Geocoding / reverse geocoding: no consumer yet; would send coordinates off-device
  (ADR 0015 minimum data).
- Member display names / profiles: no profile model exists in the domain or the API;
  the map labels people the way every other screen does (account id). A profile
  phase owns this.
- Server-side Places proxy: only needed if the Android key restriction proves
  insufficient; documented as the escalation path.

## 5. Implementation plan and checkpoints

**Checkpoint A — configuration boundary + models.** Places SDK 5.3.0 in the catalog
(fixed version), `PlaceKind`/`PlaceRules`, `Place` changes, codec v2, `PlaceService`
rules, `MapCameraPolicy`, `MapPresenter.hidden`. JVM tests: shared + app.

**Checkpoint B — production map.** ViewModel state (scope, hidden, sharing, problem,
camera), adapter (Compose markers, bounds, loaded), screen redesign, no-key and
configured branches. JVM tests for the ViewModel's decisions; instrumented
`MapScreenStateTest` updated for the new copy.

**Checkpoint C — places.** `GooglePlacesDataSource`, DI binding, search ViewModel and
screen, kinds on list/detail/create, attribution. JVM tests for error classification and
the search ViewModel; instrumented: search screen's NotConfigured state on the no-key
build; full flow on a keyed build.

**Checkpoint D — validation, review, docs.** Lint, release/R8, three-run device gate,
privacy audit (no coordinate-shaped output), cost/quota documentation, ADR 0042, docs,
diff review, commit `Phase 13: Establish production maps and places`.

**Real-device validation that requires a configured key** (owner action: a Google Cloud
project with billing, Maps SDK for Android + Places API (New) enabled, one key with the
Android app restriction `com.cirava.app` + debug SHA-1, placed in `local.properties` as
`MAPS_API_KEY`): tiles, markers on the canvas, camera behaviour, place search, place
selection. Everything else — every state, the member list including exclusion and
revocation, saved places, the search screen's unconfigured state, the no-crash path when
the key is absent — is validated on the phone without a key.
