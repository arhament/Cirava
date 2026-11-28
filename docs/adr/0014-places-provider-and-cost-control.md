# ADR 0014 — Places provider and cost control

**Status:** Accepted — contract and policy implemented; provider deferred to Phase 6b
(EXTERNAL PROVIDER REQUIRED: Google Cloud project, billing, restricted key)
**Date:** 2026-09-16

## Context

Discovery ("find my daughter's school") needs a provider. Google's Places SDK for
Android (New) 5.3.0 is compatible with this project, but it is billed per request and
per field, requires a key and enabled billing, and brings a large transitive surface
(Glide, Volley, okhttp 2.7, Guava, AppCompat, Material). None of that can be verified
on hardware until a key exists, and nothing may be committed unverified.

## Decision

1. **No Places SDK in Phase 6.** The production build binds
   `UnavailablePlaceSearchDataSource`: every call returns `NotConfigured`, nothing leaves
   the device, and the places screen says "Place search isn't available on this build
   yet. Add a place by choosing a spot on the map."
2. **The contract exists now**, vendor-neutral, in `domain/place/search`:
   `PlaceSearchDataSource { autocomplete(query, session); details(choice, session) }`,
   `PlaceSearchQuery` (normalised text, optional bias), `PlaceSearchResult` (text only),
   `PlaceDetails` (exactly id, name, location, formatted address, attributions —
   nothing else is modelled, so nothing else can be requested; since 2026-11-28 the name is
   the chosen suggestion's text, see ADR 0042 §4), `PlaceSearchError`
   (NotConfigured / NoNetwork / Timeout / QuotaExceeded / NoResults / ProviderError; no
   provider text passes through), `ProviderPlaceRef`, `PlaceSearchSessionToken`.
3. **Cost control is a tested domain policy**, `PlaceSearchCoordinator`, independent of
   the provider: one session token per search, 300 ms debounce, minimum 3 characters,
   in-flight cancellation on new input, deduplication of identical normalised queries,
   details fetched once per selection, session dropped on selection or cancel, no
   polling, no reverse geocoding. `requestCount` is the number the tests pin.
4. **The bias coordinate is coarsened to two decimals (~1 km)** before it can leave the
   domain — the only Phase 6 path that would send a coordinate off-device.
5. **Provider data policy for Phase 6b**: store the provider place ID (exempt from
   caching limits) and only the user-confirmed name and coordinate as the user's own
   place; show `Place.attributions` and the Google attribution wherever provider data
   is displayed; do not cache other provider content. Confirm the current Google Maps
   Platform Service Specific Terms on lat/lng caching before persisting any
   provider-sourced coordinate.

## Consequences

- Phase 6b is: add `places:5.3.0`, implement `GooglePlacesDataSource` with the four-field
  mask and session tokens, enable Places API (New) on the same restricted key, add the
  attribution component, verify on the Xiaomi with a real key, and set quota alerts.
- Until then users create places by picking a spot on the map or saving their current
  position, which is an honest and complete flow.
