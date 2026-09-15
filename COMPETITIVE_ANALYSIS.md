# Cirava — Competitive Analysis

A living document. Last reviewed: 2026-09-15.

## How to read this

Every claim is tagged:

- **`[VERIFIED]`** — supported by a cited source. The source is named inline.
- **`[HYPOTHESIS]`** — Cirava's product judgement, an inference, or an untested
  assumption. Not fact.

This distinction is load-bearing. Turning a hypothesis into a stated fact — in here, in
marketing, or in a design argument — is a defect. If a claim's basis cannot be found,
downgrade it to `[HYPOTHESIS]` rather than leaving it ambiguous.

Nothing in this document authorises copying competitor UI, wording, branding or
implementations. It exists to identify *problems worth solving better*.

---

## Competitor set

| Product | Why it's here |
|---|---|
| Life360 | Category leader for family location sharing; our primary reference point |
| Apple Find My | Free, deeply integrated, the default for iOS-only families |
| Google Find Hub / Google Maps sharing | Free, cross-platform, the default fallback on Android |

---

## Life360

### Verified facts

- **`[VERIFIED]`** Sold precise location data of users — including families and children
  — to roughly a dozen location data brokers. *The Markup, 6 Dec 2021.*
- **`[VERIFIED]`** After that reporting, announced it would stop selling precise data to
  those brokers, while continuing to sell aggregated data to Placer.ai and precise data
  to Arity (an Allstate company). *The Markup, 2022.*
- **`[VERIFIED]`** Faced a proposed class action over location data sales citing that
  reporting; voluntarily dismissed with prejudice in Nov 2023. *The Markup, 1 Jun 2023.*
- **`[VERIFIED]`** US regulators requested information about its data practices following
  the investigation. *The Markup, 1 Apr 2022.*
- **`[VERIFIED]`** Paid tiers as of 2026: Silver $7.99/mo, Gold $14.99/mo, Platinum
  $24.99/mo, priced per circle rather than per member. *Life360 plans & pricing.*
- **`[VERIFIED]`** Free tier is limited to 2 Places and 2 days of location history;
  Silver 5 Places / 7 days; Gold unlimited Places / 30 days. *Life360 plans & pricing.*
- **`[VERIFIED]`** Crash Detection relies on phone accelerometer and GPS, triggers above
  roughly 25 mph, and the company states it may miss collisions due to network outages,
  algorithm error, GPS availability, sensor error or coverage gaps; it may not detect
  fender-benders or rear-end collisions. *Life360 support and product pages.*
- **`[VERIFIED]`** Widely reported user complaints centre on location not updating —
  stale positions displayed as current — and on battery drain, with third-party testing
  reporting 15–25% faster battery depletion. *Aggregated review analyses, 2026.*
- **`[VERIFIED]`** Teen resistance to the app is a documented cultural phenomenon,
  including as a social-media meme, and commentary notes that one-directional monitoring
  is associated with family conflict. *Multiple press and student-press sources, 2022–2026.*
- **`[VERIFIED]`** Introduced "Bubbles", a feature letting members share a generalised
  area instead of an exact position, in response to privacy criticism. *TechCrunch, 2020.*

### Hypotheses

- **`[HYPOTHESIS]`** The data-sales history is the most exploitable weakness in the
  category, because trust is hard to rebuild and the reporting is well documented.
- **`[HYPOTHESIS]`** Teen resistance is structural rather than cosmetic: it follows from
  asymmetric visibility, so features like Bubbles address a symptom while leaving the
  asymmetry intact.
- **`[HYPOTHESIS]`** Stale-location-shown-as-current is a *design* failure as much as an
  engineering one — the position is displayed without prominent age or uncertainty — and
  is therefore addressable by UI honesty even before engineering improvements.
- **`[HYPOTHESIS]`** Evasion caused by resentment degrades the safety outcome the
  purchaser actually wanted, making trust a safety feature rather than a soft value.
- **`[HYPOTHESIS]`** There is no first-class "event / invitation" primitive in the
  category, leaving occasion-based coordination to messaging apps. *Not verified — we
  have not audited every competitor's feature surface. Treat as an opportunity to
  validate, not a fact.*

---

## Apple Find My

- **`[VERIFIED]`** Free, with no ads. *Widely documented; comparison reviews 2026.*
- **`[HYPOTHESIS]`** Strong at device location and basic people sharing, weaker at
  family coordination, safety workflows and driving context.
- **`[HYPOTHESIS]`** Its iOS-only nature is the main structural limit for mixed-platform
  families — which is most families.

## Google Find Hub / Google Maps location sharing

- **`[VERIFIED]`** Free, cross-platform, no ads for basic location sharing. *Comparison
  reviews 2026.*
- **`[HYPOTHESIS]`** Excellent as plumbing, not designed as a family-safety product: no
  circle model, no safety workflow, no coordination layer.
- **`[HYPOTHESIS]`** Because these free options overlap substantially with paid
  competitor features, a premium tier must justify itself on genuinely differentiated
  value rather than on basic location sharing.

---

## Capability matrix

`Difficulty` and `Priority` are Cirava's own planning judgement — all
**`[HYPOTHESIS]`**. Phase numbers refer to `PRODUCT.md`.

| Capability | Competitor state | Cirava approach | Privacy implication | Difficulty | Phase |
|---|---|---|---|---|---|
| Location sharing | Mature across all three `[VERIFIED]` | Availability and freshness as separate, visible facts | Lower: honest state reduces over-collection pressure | Medium | 4 |
| Stale location honesty | Common complaint `[VERIFIED]` | `FreshnessBadge`, accuracy radius, cause + remediation | Positive | Low (UI) / Medium (engine) | 1 / 4 |
| Battery cost | 15–25% faster drain reported `[VERIFIED]` | Geofence- and activity-first, adaptive sampling, measured before claimed | Lower collection | High | 4 |
| Who viewed me | No equivalent found `[HYPOTHESIS]` | Undisableable view audit log (ADR 0003) | Strongly positive | Medium | 11 |
| Symmetric visibility | Asymmetric by design `[HYPOTHESIS]` | Mutual by default, configurable, never covert | Strongly positive | Medium | 3 |
| Approximate sharing | Bubbles exists `[VERIFIED]` | `LocationPrecision.Approximate` as a first-class choice, never shown as degraded | Positive | Low | 4 |
| Places / geofences | Tiered and capped on free plans `[VERIFIED]` | Core places not paywalled; geofence budget manager | Neutral | Medium | 5 |
| Crash detection | Exists, with stated limits `[VERIFIED]` | Only if we can state limits as plainly; no capability claims we can't meet (gate 11) | Neutral | High | 6 |
| Emergency services contact | Life360 offers dispatch on paid tiers `[HYPOTHESIS]` | Not claimed until actually implemented and legally supported | — | Very high | TBD |
| Gatherings / events | None found `[HYPOTHESIS]` | First-class entity with lifecycle, RSVP, ETA, arrival, auto-expiring sharing | Positive: bounded, occasion-scoped sharing | Medium | 8 |
| Temporary circles | Not a first-class concept `[HYPOTHESIS]` | Expiry intrinsic, countdown always visible | Strongly positive | Medium | 3 |
| Notification volume | Excessive alerting reported, including false arrival alerts `[VERIFIED]` | Anomaly-first, budgets, digests; safety alerts exempt | Neutral | Medium | 7 |
| Degraded-tracking honesty | Users must self-diagnose `[VERIFIED]` | `DegradedBanner` naming cause and fix; self-healing detection | Positive | Medium | 4 |
| Data sale | Precise data sold historically; Arity ongoing `[VERIFIED]` | Never. Not brokers, insurers, or aggregated segments | Strongly positive | N/A | — |
| Care / elder mode | Not a focus `[HYPOTHESIS]` | Inactivity and check-in escalation, framed as care not surveillance | Needs care | Medium | 13 |
| Non-user sharing links | Limited `[HYPOTHESIS]` | Scoped, expiring, revocable — after a security review | Needs review | Medium | 11 |
| Turn-by-turn navigation | Google/Apple own this `[VERIFIED]` | Hand off via platform intent. Do not rebuild (gate 12) | Neutral | Low | 8 |
| Pricing | Up to $24.99/mo `[VERIFIED]` | Safety-critical features never paywalled; charge for depth | — | — | 14 |

---

## Standing rule

Do not build a feature because a competitor has it. For each candidate ask: *does this
make Cirava meaningfully better?* If the answer is no, do not build it for parity. The
goal is better outcomes, not more features.

## Sources

- The Markup — "The Popular Family Safety App Life360 Is Selling Precise Location Data
  on Its Tens of Millions of Users", 6 Dec 2021.
- The Markup — "Following Markup Investigation, U.S. Regulators Questioned Life360's
  Data Practices", 1 Apr 2022.
- The Markup — "Life360 Sued for Selling Location Data", 1 Jun 2023.
- Life360 — Plans and pricing pages, 2026.
- Life360 — Crash Detection product and support documentation, 2026.
- TechCrunch — Life360 "Bubbles" launch, 12 Oct 2020.
- Third-party review and comparison analyses of Life360 accuracy and battery behaviour,
  2026.

Re-verify before relying on any of this in a decision: competitor pricing and features
change, and several of these are point-in-time observations.
