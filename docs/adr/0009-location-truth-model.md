# ADR 0009 — The location truth model

**Status:** Accepted (implemented in Phase 5)
**Date:** 2026-09-16

## Context

Cirava's differentiator is that it never presents a position as more current, precise,
available or authorised than it is. Phase 2 gave the domain two orthogonal axes —
availability and freshness — with provisional thresholds. Phase 5 had to make the
engine produce values that can honour that promise on real Android, where a fix has
two clocks, may be coarsened by the OS, may come from a mock provider, and may be
delivered minutes after it was captured.

## Decision

1. **A sample is a record of what is known, not a pair of doubles.** `LocationSample`
   carries `coordinate`, `capturedAt`, `receivedAt`, nullable `accuracyMeters` /
   `altitudeMeters` / `speedMps` / `bearingDegrees`, `source`, `accuracyMode`, `mocked`
   and `clockSkewSuspected`. `Coordinate` rejects NaN, infinity and out-of-range values
   at construction and redacts its own `toString`.
2. **Two timestamps, two clocks.** `capturedAt` is derived from Android's monotonic
   elapsed-realtime delta, which is immune to the wall clock being set; `receivedAt`
   comes from the injected `Clock`. The provider's wall-clock stamp is compared against
   the derivation and disagreement beyond `TimestampPolicy.skewTolerance` flags the
   sample rather than trusting either value. A negative delta (a fix from the future)
   rejects the sample; nothing is ever manufactured. Age is always measured from
   `capturedAt`.
3. **Accuracy mode comes from the grant, never from the number.** `Precise` /
   `Approximate` / `Unknown` is read from the actual permission state on every
   registration. A 20 m reading does not prove precise permission.
4. **Sources are only what the platform can establish.** `gps` → `Gnss`, `network` →
   `Network`, `passive` → `Passive`, anything else — including the fused provider — →
   `Unknown`. `GeofenceTransition` and `ManualCheckIn` are contract values with no
   producer yet.
5. **An accuracy radius is never invented.** `null` when the platform supplied none; the
   UI then says "accuracy not reported".
6. **The platform stays behind `LocationDataSource`**, implemented by
   `AndroidLocationDataSource` over `android.location.LocationManager`. Play Services'
   fused client was rejected for this phase: it would add a runtime dependency and a
   GMS requirement, and reports every fix as "fused", losing the source distinction
   above. The platform fused provider on API 31+ gives the same engine on GMS devices.
   Swapping providers means replacing one class.
7. **Truth is a derived value.** `LocationTruth.derive(state, now, policy, need)` is pure:
   no permission beats everything, then the location switch, then the engine phase
   (`Idle`, `Acquiring`, `Positioned`, `ProviderUnavailable`, `Failed`). A last-known
   position is carried with `isLastKnown = true` and its own freshness. Caveats
   (background restricted, power saver, mocked, clock skew) are attached, never
   substituted. The ViewModel re-derives every second from the injected clock so a
   position that stops updating visibly ages.
8. **The map-ready contract is `LocationPresentationModel`**: headline, detail,
   remediation, coordinate, accuracy radius, accuracy mode, freshness, age label,
   captured-at, source, last-known and collecting flags, caveats. No vendor type
   appears in it. A consumer must not draw a coordinate without its radius (when
   present), mode, freshness and age.

## Consequences

- Freshness thresholds remain `FreshnessPolicy.InitialDefaults` and remain provisional.
  `LocationTelemetry` now records inter-update intervals and capture-to-receive latency
  (never coordinates) so the next revision is derived, not chosen.
- The API 28–30 provider path (GPS + NETWORK) is compiled and unit-tested but not
  hardware-verified; TESTING.md says so.
- Observed on the Xiaomi under approximate permission: a coarsened 2000 m sample captured
  4 min 17 s before delivery. Without two timestamps it would have read "Live".
