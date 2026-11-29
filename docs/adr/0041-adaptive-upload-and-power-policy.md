# ADR 0041 — Adaptive upload and power policy

**Status:** Accepted (implemented in Phase 12; every number provisional). Extends ADR 0011.
**Date:** 2026-09-20

## Context

Uploading every fix would spend battery, bandwidth, server writes, fan-out and storage
on telling viewers nothing — a phone on a desk reporting every five seconds is the
canonical waste. One fixed cadence for everyone would be wrong in both directions: too
slow for a drive, too fast for a night on a nightstand. ADR 0011's sampling policy had
the same stance for collection and marked its numbers as unvalidated; this ADR extends
it to what leaves the phone.

## Decision

1. **`RemoteLocationUploadPolicy` (shared, pure) answers one question per fix:** is this
   point materially useful to an authorised viewer? Inputs: the fix, the last accepted
   point, and a coarse `UploadSituation` (sharing precision, power save, battery band,
   safety active, driving active, foreground, network). It classifies movement from
   speed, or from displacement over time when the platform gives no speed, into
   Stationary / Walking / Driving, and reads **time and distance together** per class.
2. **Initial defaults** (configuration, not constants): stationary ≥ 5 min *and* ≥ 50 m;
   walking ≥ 30 s and ≥ 25 m; driving ≥ 10 s and ≥ 100 m; a safety session or an active
   drive ≥ 10 s with no distance floor; approximate sharing never faster than 2 min;
   power save ×2, low battery ×2, critical ×3 — except that **a safety session is never
   slowed**. A fix worse than 200 m waits for a better one unless the last point is older
   than 10 min, after which the next acceptable fix goes whatever the cadence says, so a
   viewer's "updated X ago" never drifts unbounded while the person shares.
3. **Coalescing, not queueing.** While offline or held back, the phone keeps *one*
   candidate — the newer fix, unless it is much less accurate than one captured moments
   before — and sends it when the network returns. Intermediate points are never
   replayed; the trail on the server is spaced by its own policy.
4. **`LocationPowerPolicy` plans collection for continuous sharing** by movement and
   battery: stationary → balanced, 2 min; walking → balanced, 15 s; driving → high accuracy,
   5 s; safety → high accuracy, 5 s; approximate → low power, 60 s. **No plan filters by
   distance** (revised 2026-11-29: with 25 m and 10 m floors a still phone received no fix,
   so nothing was sent and its watchers saw it go stale while sharing — 66 minutes on the
   owner's Xiaomi — and a person who stopped walking or parked stayed on that plan, since
   movement is read from fixes). The upload policy above does the thinning. Power save and battery bands stretch intervals and never ask for
   high accuracy. The engine restarts its registration when the plan changes. Foreground
   use keeps ADR 0011's plan.
5. **Battery bands are coarse.** Bands (Normal / Low ≤20 % / Critical ≤10 %, charging =
   Normal) feed the policies. Since 2026-11-29 the exact level and charging state are also
   sent with each point for the people who may see it (V026). Battery never revokes sharing.
6. **What changes these numbers:** `LocationTelemetry` on real days, the owner-run
   outdoor benchmark, and an hour of `batterystats` under continuous sharing —
   recorded in `docs/ops/location-provider-benchmark.md` when they exist.

## Consequences

- Server-side expectations: at these defaults a stationary sharer costs ~12 points an
  hour, a walker ~120, a driver ~360; the trail keeps at most 12 an hour of any of them.
- The policy is unit-tested for its invariants (time and distance together, staleness
  wins, safety unslowed, approximate never fast, offline never publishes, older never
  resent), not for its numbers.
