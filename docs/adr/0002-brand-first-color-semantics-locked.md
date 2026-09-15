# ADR 0002 — Brand-first color, semantic roles locked

**Status:** Accepted
**Date:** 2026-09-15

## Context

The Compose template enabled Material You dynamic color by default, which recolors the
app from the user's wallpaper. Two problems for Cirava specifically:

1. Cirava is meant to have its own recognizable identity, not to look like a different
   app on every device.
2. Cirava is a safety product. `danger`, `warning`, `success` and `info` carry meaning
   a user must read correctly under stress. A wallpaper-derived hue shift on those roles
   is a safety defect, not a cosmetic one.

## Decision

- `CiravaTheme(dynamicColor = ...)` defaults to `false`. Cirava ships its own palette.
- The semantic roles in `LocalCiravaExtendedColors` are fixed constants and are never
  derived from dynamic color, regardless of that parameter.
- If dynamic color is ever offered as a user preference, it may re-tint Material
  surfaces only. Semantic roles stay locked.

## Consequences

- Cirava looks the same on every device, which is the intent.
- Semantic color contrast can be guaranteed and tested, because the values are known
  at build time. See `CiravaExtendedColorsContrastTest`, which enforces WCAG AA.
- We forgo Material You personalization as a selling point. Accepted.
