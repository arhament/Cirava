# ADR 0042 — Production maps and places

**Status:** Accepted (implemented in Phase 13; tiles and provider search EXTERNAL PROVIDER
REQUIRED — one restricted key the owner creates)
**Date:** 2026-09-20

## Context

Phase 6 built the map and places the right way round — the domain owns the semantics,
one file owns the vendor, the key is build-time configuration, saved places are private
and encrypted, and search is a tested contract with no provider (ADRs 0013–0015). Phase
12 then made other people's locations real: a server-decided, encrypted cache of what
this person may see, with revocation and unavailable members (ADR 0038). Phase 13 turns
those into the production surface: the map over Phase 12's data with every state
intentional, the Places SDK behind the existing contract, and meaningful places
(Home / School / Work).

## Decisions

1. **Maps stay as decided in ADR 0013.** Maps Compose 8.3.1 (Kotlin ≤ 2.3 metadata),
   `GoogleMapAdapter` the only file importing Maps types, the platform "my location"
   layer off, the key as a manifest placeholder from `MAPS_API_KEY`. The adapter now
   draws Cirava's own markers with `MarkerComposable` (a dot for this device, a lettered
   disc for a person, a lettered tile for a place — no vendor pins), frames bounds, and
   reports when the first frame is drawn.

2. **Places SDK for Android (New) 5.3.0**, the latest on Google's Maven (2026-09-20),
   behind the unchanged `PlaceSearchDataSource`. `data/place/search/GooglePlacesDataSource`
   is the only file importing `com.google.android.libraries.places` types;
   `features/place/search/GoogleAttribution.kt` references only its "Powered by Google"
   drawables. The legacy Places SDK / `Place.Field.NAME`/`LAT_LNG`/`ADDRESS` do not
   exist in 5.3.0, so there is no deprecated path to take; the SDK is initialised with
   `initializeWithNewPlacesApiEnabled`. Why not the Places *Web Service* through the
   backend: it would move billing and abuse to Cirava's server and require a proxy,
   rate limits and audit for data Cirava does not keep — the escalation path if an
   Android-restricted key ever proves insufficient, not the default.

3. **One key.** The same Android-restricted key serves Maps and Places. It reaches
   the Places SDK through `ManifestMapConfiguration.withKey`, which hands the manifest
   value to one initialisation call and to nothing else; no `BuildConfig` field, no
   second key, no secrets plugin. DI binds the Google adapter only when the key is
   present (`MapModule`), so a build without one never initialises Places and every
   search entry point is hidden rather than dead.

4. **Field mask and sessions are the cost.** Exactly `ID, LOCATION, FORMATTED_ADDRESS`
   (`GooglePlacesDataSource.FIELDS`, pinned by a test), all Essentials fields. *Amended
   2026-11-28:* the mask first included `DISPLAY_NAME`, a Pro field; the billing report showed
   that a session ended by a Pro field is billed as "Place Details Enterprise + Atmosphere"
   (1,000 free a month). The place's name is now the text of the suggestion the person chose
   (`details(choice, session)`), so the details request stays in the Essentials tier. The domain's session token maps to one SDK
   `AutocompleteSessionToken`, sent with every autocomplete and with the one details
   request that ends the session. Offline is checked before a request (no request, no
   cost); a coroutine cancellation cancels the Play task. The rest of the policy is
   `PlaceSearchCoordinator`, unchanged: 300 ms debounce, ≥ 3 characters, dedup, details
   once, nothing in the background, no reverse geocoding.

5. **What a saved place keeps** (data policy of ADR 0014, now exercised): the name and
   kind the person confirmed, the coordinate, the formatted address, and the provider's
   place id (`Place.providerRef`, source `GooglePlace`). No other provider content is
   stored; attributions are displayed with the details and not persisted. The provider
   response is gone when the screen moves on.

6. **Meaningful places.** `PlaceKind { Home, School, Work, Custom }`; the first three
   are singular per owner (`PlaceRules.holderOf`, enforced by `PlaceService` on create
   and `setKind`, refused with the holder's name), custom is unbounded. Layout 2 of the
   encrypted record adds kind and provider ref; layout 1 (Phase 6) is still read as
   custom places. Kinds are what later features (arrival alerts, planning, navigation
   destinations) will address; none of those is built here.

7. **The map shows the Phase 12 truth, scoped and explained.** `MapStateAssembler`
   (pure, tested) composes the state: scope = everyone or one circle, where a circle
   scope keeps only the people the server listed *for that circle*; the people not
   drawn are listed with the one reason the viewer may know (`MapPresenter.hidden`:
   stale with its age, not sharing with you, nothing received yet, stopped sharing);
   a failure to reach the server dates the picture ("showing what was last confirmed
   5 min ago — you're offline") instead of erasing it; what this device publishes is
   said on the map in the location screen's words. The marker rule is unchanged: drawn
   only when Allowed, with a coordinate, not stale; a stale reading is never drawn as a
   position.

8. **Camera is a policy, not a reflex.** `CameraMode` (Follow / FitAll / Focus / Manual)
   → `MapCameraPolicy` → `CameraTarget` (Point / Bounds / Keep). Manual is never
   overridden by data; fit frames people (not places) and refuses to zoom into a tight
   cluster; focus falls back to follow when the marker is gone; nothing ever points at
   a fabricated position. The ViewModel outlives the screen, so scope and camera survive
   navigation; the canvas's "loaded" flag is the screen's.

9. **Privacy on this surface.** No coordinate in any log, note or hidden-person line
   (the coordinate-pattern audit of the device gate covers the map); the only
   coordinate that leaves the device for Places is the ~1 km-coarsened bias; a revoked
   member disappears by the Phase 12 rule and cannot be resurrected from the cache;
   `FLAG_SECURE` on the map and the search screen.

10. **No backend change.** Saved places stay device-local, private and encrypted.
    Circle-shared / synced places need a grant-shaped consent object, server storage,
    audit and deletion semantics (ADR 0015 consequences) and are deferred with reasons in
    `docs/plans/phase-13-plan.md`, as are geocoding, profiles/display names and every
    navigation, routing, geofence, history and AI feature named in the brief.

## Consequences

- Tiles, canvas markers, camera behaviour, provider suggestions and selection are
  verified on the Xiaomi only with a key the owner creates (Google Cloud project with
  billing; Maps SDK for Android and Places API (New) enabled; Android app restriction
  `com.cirava.app` + the debug SHA-1, a second key or fingerprint for release; API
  restriction to those two; a budget alert and per-API quotas). Setup is in
  `infra/local/README.md`; SECURITY.md carries the restriction table.
- Everything else — every map state, the people section with exclusion and revocation,
  saved places, kinds, the search screen's states — is verified without a key: JVM
  tests, instrumented tests with a test-only host, and the device gate.
- The debug APK grows by the Places SDK's transitive surface (AppCompat, Glide, Volley,
  okhttp 2.7.2, Guava); release is shrunk by R8 with the SDK's own consumer rules.
- `maps-compose` remains pinned at 8.3.1 until the project's Kotlin compiler is ≥ 2.4.
