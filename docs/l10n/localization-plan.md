# Localization plan

**Status (2026-11-22): the app's own copy is in string resources; English is still the only shipped
language.** `node infra/local/string-audit.mjs --check` reports 0 literals outside the allow-list.
A second language is now a translation task (plus the gaps under "Still English" below), not a code one.

| Measure (`node infra/local/string-audit.mjs`, rewritten 2026-11-22) | Count |
|---|---|
| User-facing literals in Kotlin outside the allow-list | **0** |
| Allow-listed, each with its reason (`docs/l10n/literal-allowlist.json`) | 54 occurrences, 51 entries |
| Resources in `res/values/strings.xml` | 1,881 strings + 36 plurals |

How it was done (2026-11-22): `*Copy` objects, view-model messages, notification templates and
channels, and component labels return `UiText` (`core/text/UiText.kt`): a resource id plus
arguments, a plural, a join with a translatable separator, or `Raw` for text that is not Cirava's
(names, server messages). Composables resolve it with `.resolve()`, notification and foreground-service
code with `.resolve(context)`. Unit tests resolve through `testing/TestStrings.kt`, which reads
`strings.xml` itself, so every test still asserts the exact English sentence and also proves the
resource exists and is escaped. Instrumented tests use `testing/str()`. New resources go in with
`node infra/local/add-strings.mjs <entries.txt> "<comment>"`, which does Android's escaping and quotes
edge spaces.

### Allow-listed, and why (docs/l10n/literal-allowlist.json)

| Reason | Entries | What it means for Urdu |
|---|---|---|
| Machine values that look like words (icon builder names, HTTP-status codes, wire enums, an idempotency key) | 15 | Never shown |
| Transport fallbacks in the server-message slot ("That couldn't be done. Try again.") | 17 | Shown in English, like server text, until the API's reason codes are mapped (item 5 below) |
| Validation messages in the shared module's `InvalidInput(String)` | 15 | Shown in English if a screen's own check is bypassed; needs typed reasons in `shared` |
| Build-configuration diagnostics (no server on this build) | 3 | Never on a release build |
| `PersonNames` English default (unit tests only; the app installs the resource) | 1 | Never shown |

### Still English in a translated build

- Server text: refusal messages, privacy-section titles and retention lines, the trip and freshness
  words inside assistant cards.
- `shared/…/AutomationSummary`: the one sentence generator the builder preview and the server's
  notification share. Localizing it needs a per-language generator or a server-side locale.
- `shared/…/TrafficDelay.label` still exists (with its test) but the app no longer shows it:
  `GuidanceCopy.delay` does.
- Kept verbatim because the brief was "exact wording", worth fixing in English first:
  "Driving 4 min ago ago" (`activity_copy_label_aged`), "Your last position was sent never.",
  "A device was signed out from on <device>". One deliberate change: "within about 1 metre"
  (it read "1 metres").

### Before the migration (2026-10-31)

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
