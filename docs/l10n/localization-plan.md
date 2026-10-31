# Localization plan

**Status (2026-10-31): not complete.** English is the default and the only shipped language.

| Measure (`node infra/local/string-audit.mjs`) | Count |
|---|---|
| User-facing literals in Kotlin, 2026-10-30 | 1,258 in 72 files |
| User-facing literals in Kotlin, 2026-10-31 | **756 in 54 files** |
| Resources in `res/values/strings.xml` | 603 (602 strings + 1 plural) |

What moved: the app shell (tab bar with a real plural, You hub, name dialog) by hand, then every plain
literal at a composable call site by `node infra/local/extract-strings.mjs --write` — `Text`,
`ListRow`, `SectionHeader`, `BackLink`, `ScreenHeader`, `ActionPill`, `EmptyState`/`ErrorState`
arguments, and plain-text arguments of the app's own `@Composable` functions (`SwitchRow("Pinned", …)`).
The English is byte-for-byte unchanged, so screen tests keep their meaning.

What remains (the 756) is the hand-migration work below: `*Copy` objects, strings built with
`$` interpolation (they need placeholders and often `<plurals>`), `semantics { contentDescription }`
labels, and view-model messages. Cirava must not be described as localized while the audit reports literals.

**Guards against regression:** `HardcodedStringGuardTest` (unit tests) fails on a plain literal in
`Text`/`ListRow`/`SectionHeader`/`ScreenHeader`/`BackLink`/`ActionPill`; `node
infra/local/extract-strings.mjs --check` exits 1 when any call site the extractor understands holds a
literal (it currently reports 0).

## Order of work (largest user impact first)

| Step | Files | Literals | Notes |
|---|---|---|---|
| 1. Safety | `SafetyCopy`, `SafetyHomeScreen`, `StartCheckInScreen`, `EmergencyContactsScreen`, `SafetyAlertScreen` | ~130 | The words someone reads in an emergency; plurals for durations |
| 2. Sign-in | `AuthCopy`, `AuthEntryScreen`, `SessionScreen` | ~90 | First thing a new person sees |
| 3. Map and location | `MapScreen`, `MapCopy`, `LocationCopy`, `LocationScreen`, `ActivityCopy` | ~90 | Freshness words ("Live", "2 min ago") need plurals and relative-time APIs |
| 4. Circles | `CircleCopy`, circle screens | ~175 | `CircleCopy` is the largest single file |
| 5. Messages and calls | `MessagingCopy`, conversation screens, `CallScreen` | ~120 | |
| 6. Planner, driving, automation, membership, assistant, privacy | remaining | ~600 | |

## How each file moves

1. `*Copy` objects stay as the single place copy is chosen (their unit tests pin the *choice*), but return
   `@StringRes`/`@PluralsRes` ids plus arguments instead of English; screens resolve them with
   `stringResource`/`pluralStringResource`. Tests then assert ids, not English sentences.
2. Every count uses `<plurals>`; never `"$n item(s)"`.
3. Dates and times use `DateTimeFormatter.ofLocalized…` (already done on the location screen and
   membership) — not fixed patterns like `d MMM yyyy`, which do not reorder for other locales.
4. Content descriptions move with their visible text; a translated screen must not speak English.
5. Server-sent text (refusal messages) stays English until the API returns reason codes the app maps
   to resources — every refusal already carries a `reason` code, so this is a client change.

## Urdu and right-to-left

Cirava's first market (Pakistan) makes Urdu the obvious second language. Readiness today:
`android:supportsRtl="true"`; directional icons use `Icons.AutoMirrored`; layouts use start/end, not
left/right; display names accept Urdu script (`ProfileFlowTest` checks it). **No Urdu strings ship**
until a fluent reviewer has translated and checked them on a device. The review sheet is
`docs/l10n/ur-review.csv` (regenerate with `node infra/local/l10n-review-sheet.mjs`; a row a reviewer
marks `reviewed by <name>` survives regeneration). 29 shell strings carry **unreviewed drafts** from
`docs/l10n/ur-drafts.json`; the other rows are untranslated. There is deliberately no
`res/values-ur` yet: an unreviewed safety message in
the wrong register is worse than English. Before shipping Urdu: Noto Nastaliq Urdu or the system font
at line heights that do not clip Nastaliq's tall ascenders, and an RTL pass on every screen (the map
sheet, the pills and the bottom bar mirror automatically; custom drawing does not).
