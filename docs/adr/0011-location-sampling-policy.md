# ADR 0011 — Location sampling policy

**Status:** Accepted — values are INITIAL DEFAULTS, SUBJECT TO TELEMETRY VALIDATION
**Date:** 2026-09-16

## Context

Location is the most battery-sensitive thing Cirava does, and nothing about the real
cadence, latency or cost on real devices has been measured. A policy with many inputs
that nobody has measured would be complexity without evidence.

## Decision

1. `SamplingPolicy.plan(mode, accuracyMode, powerSaveMode): SamplingPlan?` is a small
   pure function. `Idle` yields `null` — nothing is registered. `ForegroundUse` yields
   balanced-power, 5 s desired / 2 s minimum for precise permission and low-power,
   30 s / 15 s for approximate or unknown (the platform throttles coarse apps far
   beyond that anyway). Power-save mode doubles the intervals and changes nothing else.
   High accuracy is never requested by default.
2. The plan maps onto the platform `LocationRequest` (quality, interval, minimum
   interval, maximum delay) on API 31+ and onto `minTime` on 28–30.
3. No battery percentage is promised. `LocationTelemetry` records sample count,
   last/median/max inter-update interval and median/max capture-to-receive latency in
   memory, identifier-free and coordinate-free, and is not shown to users. The next
   revision of this table and of `FreshnessPolicy` is derived from it.
4. Activity Recognition is not added; nothing in Phase 5 needs it.

## Consequences

- Retuning is a configuration change: the policy is injected, tests pin its shape (Idle
  plans nothing, approximate ≤ precise, power saver only stretches), not its numbers.
- First observations on the Xiaomi (Android 15, indoors, BALANCED 5 s / 2 s): first fix
  within seconds when a foreground activity is present; none within 90 s for an
  activity-less process (background limits); capture-to-receive latency 12–83 ms for
  live fixes. These are observations, not targets.
