# ADR 0037 — Location provider abstraction and the fused client

**Status:** Accepted (implemented in Phase 12). Revises ADR 0009 §"provider choice".
**Date:** 2026-09-20

## Context

ADR 0009 chose `android.location.LocationManager` over Google Play's fused client on
purpose: no dependency, no GMS requirement, an honest provider name per fix. Phase 12
makes location leave the phone, and a phone that is shared with continuously wants
the best cadence and accuracy the device can give for the least battery. The question
was whether Play's client earns its dependency, and it could only be answered on
hardware (`docs/ops/location-provider-benchmark.md`).

## Decision

1. **The boundary stays `LocationDataSource`.** It already was the abstraction the plan
   called `LocationProvider`; a second name would have been a duplicate. Everything above
   it — engine, truth model, freshness, upload policy — is untouched and cannot tell
   which client produced a sample.
2. **Two implementations, one selector.** `FusedLocationDataSource` on
   `play-services-location` 21.4.0 and the existing `AndroidLocationDataSource`, behind
   `LocationProviderSelector`, which picks the fused client when
   `GoogleApiAvailability` says Play services are usable and the platform client
   otherwise — decided at every registration, so a device that gains or loses Play
   services is followed without a restart. Both share `LocationMapping`, so a fix means
   the same thing whichever produced it: the fused client reports no physical origin, so
   its samples say `LocationSource.Unknown`, exactly as ADR 0009 reasoned for the
   platform's own fused provider.
3. **The fused client is the default.** On the Xiaomi it was equal or better in every
   scenario and materially better with a warm GPS (10 fixes against 2 in the same
   minute), it honours a displacement filter (`setMinUpdateDistanceMeters`), and it
   costs nothing the phone did not already carry for passkeys and push.
4. **What the benchmark also proved shapes the rest of Phase 12:** indoors, both clients
   are bound by the network provider's 30-second cadence; approximate permission is
   2 km once a minute for both; and **an app with no visible activity receives nothing
   from either** — the Android 10+ background rule, which is why continuous sharing is a
   foreground service (ADR 0040) and why the benchmark launches `MainActivity` first.

## Consequences

- `SamplingPlan` gains `minDisplacementMeters`; the platform client ignores it (its
  `LocationRequest` has no equivalent for the fused provider), the fused client applies it.
- The selector's `forced` choice exists for the benchmark and the device tests only; it
  is never set by product code.
- Owner-run measurements still owed: outdoors walking and driving, mocked location,
  battery per hour of continuous sharing (the benchmark harness records them all).
