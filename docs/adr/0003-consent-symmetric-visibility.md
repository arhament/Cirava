# ADR 0003 — Consent-symmetric visibility and a location view audit log

**Status:** Accepted (product direction; implementation lands with circles, Phase 4)
**Date:** 2026-09-15

## Context

The dominant incumbent in this category is widely resented by the people being
tracked — it became shorthand for parental surveillance, and one-directional
monitoring reliably produces evasion, which defeats the safety outcome the product
was bought for. The same incumbent was also found selling precise location data for
millions of families, including children.

Cirava's differentiator is therefore trust, not tracking capability. Trust has to be
structural: a privacy setting a teenager does not believe is worthless.

## Decision

1. **Symmetric visibility by default.** If a member can see your location, you can see
   theirs. Circle configuration may adjust this, but symmetry is the default state, not
   an option buried in settings.
2. **A view audit log that cannot be disabled.** Every member can always see who viewed
   their location and when. This is non-negotiable and not configurable by circle
   owners, admins, or account tier.
3. **No covert mode, ever.** Cirava will not ship a configuration in which someone is
   tracked without a persistent, visible indication that they are being tracked. This
   also closes the app's most obvious abuse vector (intimate-partner surveillance).
4. **No sale of user data.** Not to brokers, not to insurers, not as "aggregated"
   audience segments. Monetization comes from subscriptions for depth, never from data.

## Consequences

- Cirava is less attractive to a buyer who specifically wants covert oversight. This is
  an accepted, deliberate trade: that user is not our customer.
- Authorization must be enforced server-side before any location read, and every read
  must be recorded as an auditable event. This shapes the Phase 4 permission model and
  the Phase 5 location engine — a view is a logged operation, not a cache lookup.
- The audit log itself is sensitive data and is subject to the same retention and
  minimization rules as location.
