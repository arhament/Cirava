# ADR 0001 — `android.disallowKotlinSourceSets=false` for KSP under AGP 9

**Status:** Accepted (temporary — has a removal condition)
**Date:** 2026-09-15

## Context

Hilt's annotation processor runs through KSP. KSP registers its generated source
directory using the legacy `kotlin.sourceSets` DSL, which AGP 9's built-in Kotlin
compilation model rejects:

```
Using kotlin.sourceSets DSL to add Kotlin sources is not allowed with built-in Kotlin.
```

Two alternatives were tried and rejected, both verified against this project:

1. **Opt out of built-in Kotlin** (`android.builtInKotlin=false`) and apply the
   standalone `org.jetbrains.kotlin.android` plugin. This fails outright on AGP 9.4:
   the plugin casts the Android extension to `com.android.build.gradle.BaseExtension`,
   which `ApplicationExtensionImpl` no longer satisfies. AGP also reports the opt-out
   itself as deprecated for removal in AGP 10, so this is a dead end in both directions.
2. **Drop KSP/Hilt.** Rejected: DI is a foundational requirement, and hand-rolling it
   would cost more than carrying one flag.

## Decision

Keep built-in Kotlin active and set `android.disallowKotlinSourceSets=false` in
`gradle.properties`, which permits KSP's source-set registration.

## Consequences

- AGP prints an "experimental option" warning on every configuration. Accepted noise.
- The flag is experimental, so an AGP upgrade could change or remove it. Any AGP bump
  must re-verify `assembleDebug` and `kspDebugKotlin` before landing.

## Removal condition

Remove this flag once KSP registers generated sources via `android.sourceSets` (i.e.
supports built-in Kotlin natively). Tracking: https://github.com/google/ksp/issues/2729
