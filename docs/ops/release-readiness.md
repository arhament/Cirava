# Release readiness gate (2026-10-31)

**Verdict: Not Ready.** The code is in release-candidate condition for what can be built and
tested without the owner's accounts, but Cirava cannot be released: the release build has no server
to talk to (there is no hosted backend or HTTPS domain yet), notifications while the app is closed
need Firebase, and several safety-relevant behaviours have only been shown on one phone on one
network. Nothing below is marked working because an adapter or a mock exists.

Baseline: branch `master`, clean tree, start `40e7c3b` (backup `D:\CiravaBackups\cirava-40e7c3b.bundle`,
verified). Phone: Xiaomi 24117RN76G, HyperOS. Installed: `com.cirava.app` 1.0 (debug),
`com.cirava.app.releasecheck` 1.0-releasecheck, `com.cirava.app.test`. Both apps are signed with the
debug key (SHA-256 `ef1fb301…`); there is no release keystore yet.

## Evidence levels

| Level | Meaning |
|---|---|
| **U** | Implemented and covered by unit or server tests |
| **D1** | Verified on one physical phone against the local server, checked server-side |
| **D2** | Verified across two physical phones — **nothing has reached this level** |
| **N** | Verified across different networks — **nothing has reached this level** |
| **X** | Requires an external account or credential the owner must create |
| **H** | Requires human or legal review |

## Features

| Feature | Evidence | What is missing |
|---|---|---|
| Email sign-in | U, D1 (local mail sink) | X: Brevo sender domain for real email |
| Passkeys | U | X: HTTPS domain + `assetlinks.json`; D1 impossible without them |
| Circles: create, invite, join, rename, leave, dissolve (now confirmed first) | U, D1 | D2 |
| Planner: tasks, shopping (remove), birthdays (remove), announcements (take down), gatherings, circle picker | U, D1 | D2 |
| Messaging: send, history on a second install and after sign-in, offline resend | U, D1 (two installs, one account, one phone) | D2, N |
| Location sharing | U, D1 (two accounts, one phone, instrumented) | D2; sharing while moving; N |
| Map | D1 with the debug key | X: Maps key restricted to the release signature |
| Place search | U | X: Places API on the restricted key |
| Safety check-in, help, alerts | U, D1 | D2 (another person seeing the alert), N |
| Safety act made offline (cancel, "I'm okay") | U, D1 — see below | Reboot on HyperOS (below) |
| Emergency contacts | U, D1 (in-app); privacy scan clean | X: Twilio for texts to people without Cirava |
| Notifications while the app is closed | U (adapter against a stand-in) | X: Firebase; then a locked-phone test |
| Calls | U; earlier on one network | D2, N, X: TURN |
| Trips, arrival, route deviation | U | A real journey (device-acceptance §3–5) |
| Driving mode shared with a circle | U, D1 (minified build, server rows checked) | D2 |
| Automations | U, D1 (instrumented against the server) | D2 |
| Assistant | U (scripted model) | X: Anthropic key and spend limit |
| Membership / Play Billing | U (controlled Play API) | X: Play Console products, testers, service account, RTDN |
| Privacy export and account deletion | U (`PrivacyFlowTest`, inventory test names every table) | H: privacy policy review |
| Localization | U (guards) | H: Urdu translation by a fluent reviewer; see counts below |
| Accessibility | U, automated audit on the phone | H: a person walking it with TalkBack |

## Safety acts made while the server is unreachable (this gate)

Measured on the phone; server stopped, the act made, server restarted, nothing tapped unless stated.
Every case checked the server's own row and that no missed-check-in alert was raised.

| Case | Before this gate | Now |
|---|---|---|
| Confirmation on screen | honest | honest; adds "If you restart your phone, open Cirava once." |
| App left open | delivered (52 s) | delivered |
| App put away, process killed by the system | **not delivered** (still Active after 2 min) | **delivered in 53 s** (cancel and "I'm okay"), launcher on screen throughout |
| Force-stop, then reopen | delivered after **> 2 min** (cold-start race) | **delivered 6 s** after opening |
| Force-stop, app not reopened | not delivered | not delivered — Android never runs a force-stopped app's jobs |
| Reboot, then unlock | not delivered | **not delivered in 15 min**; delivered 15 s after opening Cirava |

The reboot case is an OS policy: HyperOS drops a non-Autostart app's scheduled jobs at boot (both
WorkManager's and a persisted JobScheduler job were tried and observed gone). On stock Android a
persisted job survives. The owner can test with Autostart on; the app does not ask for it.

## Localization (exact)

| Measure | Count |
|---|---|
| User-facing literals by the first `string-audit.mjs`, before any migration | 1,258 in 72 files |
| String resources now (`res/values/strings.xml`), 2026-11-22 | 1,881 strings + 36 plurals (was 756 + 1) |
| Literals still in Kotlin by the rewritten audit (`node infra/local/string-audit.mjs --check`) | **0**, plus 54 occurrences (51 entries) allow-listed with reasons in `docs/l10n/literal-allowlist.json` |
| Excluded on purpose by the audit | logs, exceptions and require/check messages, routes, headers, URLs, preference keys, file names, when-keys, test tags, @Preview bodies |

The first audit paired quotes with a regular expression and missed whole areas (notification
templates, channel names, account copy); its "747" undercounted. The rewritten audit tokenizes Kotlin
and counts every literal that reads as words. What it allow-lists, and why, is in
`docs/l10n/localization-plan.md`. No Urdu ships: 29 shell strings have unreviewed drafts in
`docs/l10n/ur-review.csv`, the rest are blank.

## Accessibility

Automated audit on the phone: no unlabelled controls on Map (sheet collapsed and expanded), Safety,
Messages, a conversation, Shopping, Emergency contacts, You, Privacy; two short-target readings were
rows clipped by the bottom bar. Fixed this gate: the map's sheet and camera now honour Android's
"Remove animations", and safety alert state lines are announced (polite live regions). Not verified
by a person: focus order in dialogs and the sheet, announcement timing, large text and display size
with TalkBack on — the owner's walkthrough is `docs/a11y/talkback-walkthrough.md`. The owner's
accessibility settings and font scale were not changed.

## Release and security

| Check | Result |
|---|---|
| Release APK (R8) | builds; `infra/local/release-apk-audit.mjs`: no LAN or localhost address with a port, no Cirava `http://` origin, no backend secret, no service-account key, no test account; two Google keys (Maps, to be restricted) |
| Release network policy | HTTPS only, system trust anchors (`network_security_config.xml`); the build refuses a non-HTTPS release address |
| Release backend address | **empty** — the release build cannot reach any server until a domain exists |
| releaseCheck on the phone (same R8 rules) | opens the map, so the Navigation SDK keep rule holds |
| Dependency vulnerabilities (OSV) | 0 known in 413 shipped coordinates |
| Privacy export and deletion | server tests pass; the inventory test fails on any table it does not name |
| HawkScan | **not run** — no `HAWK_API_KEY`; no result is claimed |
| Independent penetration test | not done (owner, against a hosted staging environment) |

## Final runs on `8802b22` (this tree, nothing changed after)

| Suite | Result |
|---|---|
| `:shared:test` | 443 / 443 |
| `:backend:test` | 401 / 401 |
| `:app:testDebugUnitTest` | 493 / 493 |
| `:app:lintDebug` | 0 issues, no baseline |
| Instrumented, on the phone | **OK (179 tests)**: 170 executed and passed, **9 skipped by assumption** (staged and manual-gate tests that run only with arguments — offline-gate stages, battery stages, screen toggling, both providers) |
| `:app:assembleRelease` (R8) | builds; release APK audit passes |
| `:app:assembleReleaseCheck` (R8) | installed (checksum matched); opens the map, shows the dissolve confirmation; no crash |

## Defects found and fixed in this gate

1. A safety act made offline was not delivered while the app was closed (reproduced) — persisted
   delivery job; cold-start catch-up race fixed (c9d472a, e6b6a6c).
2. One tap dissolved a circle; leaving had no confirmation either (0cb91b8).
3. The third localization pass dropped the space between two joined sentences (9b318f7), caught by
   the on-phone circle tests; guarded by `StringResourceWhitespaceTest`.
4. The map ignored "Remove animations"; nothing announced safety state changes to TalkBack (66cff33).

## Remaining code-level gaps (not blocking for a test build, blocking for a release)

- Delivery of an offline safety act after a phone **restart** on HyperOS needs the app to be opened.
- The Kotlin copy is in string resources (2026-11-22). Still English in a translated build: server
  text (refusal messages, privacy-section titles), the shared module's validation messages
  (`InvalidInput(String)`) and its automation summaries (`AutomationSummary`). Each needs typed
  reasons from the shared module or the API before it can be translated (`docs/l10n/localization-plan.md`).
