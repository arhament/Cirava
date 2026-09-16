# ADR 0013 — Map provider and the vendor boundary

**Status:** Accepted (implemented in Phase 6; tile rendering EXTERNAL PROVIDER REQUIRED — a restricted key)
**Date:** 2026-09-16

## Context

Phase 5 made location trustworthy; Phase 6 needs a spatial surface without letting the
map become a second source of truth, a second authorization system, or a vendor
dependency that leaks into the domain.

## Decision

1. **Google Maps SDK for Android via Maps Compose**, `com.google.maps.android:maps-compose`
   **8.3.1** (pulls `maps-ktx 6.0.1` and `play-services-maps 20.0.0`). 8.3.1 is the newest
   release compiled with Kotlin ≤ 2.3; 8.4.0 and later are compiled with Kotlin 2.4, whose
   metadata AGP 9.4's built-in Kotlin 2.2 compiler cannot read (verified against the
   published POMs). The Compose BOM moves 2026.02.01 → 2026.03.00, the BOM 8.3.1 is
   built against. No other dependency.
2. **One vendor file.** `features/map/GoogleMapAdapter.kt` is the only file that imports
   `com.google.android.gms.maps` or `com.google.maps.android.compose`. It renders
   `MapMarker`s and follows a `MapViewport`; it decides nothing. Replacing the provider
   means replacing that file.
3. **The domain owns the semantics.** `domain/map` holds `MapMarker` (kind, coordinate,
   label, freshness, accuracy radius and mode, last-known flag, accessible description),
   `MapViewport`, `MemberLocation`, `MapAvailability`, and the pure `MapPresenter` that
   builds markers only from Phase 5's `LocationPresentationModel`, visible places, and
   member locations whose evaluator decision is `Allowed`. No `LatLng`, `GoogleMap` or
   `CameraPositionState` exists outside the adapter.
4. **No `MapRepository`.** Rendering is UI infrastructure; abstracting it would be a
   fake boundary.
5. **The platform "my location" layer is off.** Cirava draws its own marker from the
   truth model; the map can never show a position the engine did not report.
6. **The key is build-time configuration, never source.** `MAPS_API_KEY` in the
   developer's git-ignored `local.properties` → a manifest placeholder for
   `com.google.android.geo.API_KEY`. `ManifestMapConfiguration` checks presence only;
   absent or blank → `MapAvailability.NotConfigured`, the map is never initialised, and
   the screen says "Map isn't configured on this build". No secrets plugin, no
   `BuildConfig` field, no fake key. The no-key build is a first-class, tested state.
7. **Camera policy.** The viewport follows the person until they pan or zoom; from then
   it stays where they put it until they tap Recenter. Initial viewport: own position,
   else first saved place, else a neutral world view — never a fabricated position.
8. **Honesty on the canvas without colour alone:** the marker title carries freshness
   and age; stale and last-known markers are translucent; an accuracy ring exists only
   when the platform supplied a radius, dashed for approximate; and every marker has an
   accessible description repeated in a list below the canvas, so TalkBack never
   depends on the map.
9. **Screen capture is blocked** on the map (`FLAG_SECURE`), as on auth surfaces.

## Consequences

- Tiles render only on a build made with a restricted key (Android app restriction:
  package `com.cirava.app` + signing SHA-1; API restriction: Maps SDK for Android).
  Until then the engine, places and every state are verified on hardware without a
  canvas; tile rendering and camera behaviour are compiled but **not yet
  hardware-verified** (TESTING.md).
- `maps-compose` cannot be upgraded past 8.3.1 until the project's Kotlin compiler is
  ≥ 2.4, which is an AGP decision, not a catalog bump. Lint's "newer version available"
  notice for it is expected.
