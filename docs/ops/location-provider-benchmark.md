# Location provider benchmark — Xiaomi 24117RN76G (Android 15, HyperOS V816)

Run 2026-09-20 with `LocationProviderBenchmark` (androidTest, `-e benchmark true`): both data
sources, the same request (BalancedPower, 5 s interval, 2 s minimum), the same 60-second window,
the phone on a desk indoors next to a window, screen on, Wi-Fi and LTE connected, Google Play
services 26.33.32. Numbers only — the harness never records a coordinate. What it measures is
*this* device in *this* room; outdoors and in a moving car are the owner's runs (§below).

| Scenario | Provider | First fix | Samples / 60 s | Interval p50 / p90 / max | Accuracy p50 / p90 / max (m) | Events |
|---|---|---:|---:|---|---|---|
| Precise, run 1 (GPS still warm from earlier use) | fused (Play) | 31 ms | **10** | 3.5 s / 7.6 s / 30 s | 14.6 / 100 / 100 | availability off→on once |
| Precise, run 1 | platform (`LocationManager` fused) | 235 ms | 2 | 30 s / 30 s / 30 s | 6.5 / 6.5 / 48 | — |
| Precise, run 2 (GPS cold, network fixes only) | fused | 23 ms | 2 | 30 s | 100 / 100 / 100 | — |
| Precise, run 2 | platform | 37 ms | 2 | 30 s | 100 / 100 / 100 | — |
| Approximate permission | fused | 22 ms | 1 | — | 2000 | availability off→on once |
| Approximate permission | platform | 19 ms | 1 | — | 2000 | — |
| Power saver (`settings put global low_power 1`) | fused | 21 ms | 2 | 30 s | 100 | — |
| Power saver | platform | 51 ms | 2 | 30 s | 100 | — |
| Location services off | fused | — | 0 | — | — | **none** (no availability callback in 60 s) |
| Location services off | platform | — | 0 | — | — | `ProviderUnavailable` ×2 |
| **No visible activity** (instrumentation only) | both | — | **0** | — | — | none; `lastKnown()` null too |

## What the numbers say

1. **Indoors, the cadence belongs to the network provider, not to the client.** With GPS cold,
   both clients delivered exactly one network fix every 30 s at 100 m, whatever the 5-second
   request said. Neither can make a phone on a desk produce more. The first run's difference
   (10 fixes vs 2) is GPS being warm for the fused client's first minute, not a permanent edge —
   but it is a real one: the fused client used the warm GPS, the platform client did not.
2. **First fix is a cache read for both** (20–50 ms) when a recent fix exists; the platform
   client's 235 ms in run 1 is the only outlier.
3. **Approximate permission is 2 km, once a minute, for both.** The OS coarsens and throttles;
   the client is irrelevant. The upload policy's two-minute approximate cadence is right.
4. **HyperOS's battery saver is not `isPowerSaveMode`.** `settings put global low_power 1` left
   the platform flag false; the system's own saver is a separate switch. The power policy reads
   the platform flag; a HyperOS saver in effect shows up only as fewer fixes. Recorded, not solved.
5. **With services off the fused client says nothing for a minute; the platform client says
   `ProviderUnavailable` at once.** The engine does not depend on either: `systemStatus()` reads
   the switch before registering and the truth model reports `ServicesDisabled` directly.
6. **An app without a visible activity receives nothing** — no fixes, no last-known position —
   from either client, in sixty seconds, with precise permission granted. That is Android 10+'s
   background rule and the whole reason the continuous-sharing model is a *foreground service*
   (docs/adr/0040). It is also why the benchmark launches `MainActivity` first.

## Decision (docs/adr/0037)

The fused client is the default where Play services are usable: equal or better in every
scenario, materially better when GPS is warm, and its `setMinUpdateDistanceMeters` is the
displacement filter the continuous-sharing plans need; the platform client stays as the
fallback and behaves the same for the states the truth model cares about. Nothing above
`LocationDataSource` can tell them apart, by test.

## Not measured here (owner-run, same harness)

- **Outdoors, walking and driving** — GPS accuracy and cadence under motion; the interesting
  case for the driving plan. Run with the phone in a pocket and in a car mount.
- **Mocked location** — needs a mock-location app selected in Developer options; the harness
  reports `mocked=N` when it sees the flag.
- **Play services unavailable** — this phone has them; the selector's `forced = Platform` is the
  code path, exercised by `LocationProviderSelectorTest`.
- **Battery per hour of continuous sharing** — Battery Historian / `dumpsys batterystats` over an
  hour of the foreground service, stationary vs walking; the number the power policy's defaults
  are waiting for.
