# Google Play readiness (Phases 22–23, gap closure 2026-10-30)

**Current state:** see `docs/plans/cirava-recovery-and-completion-audit.md` §9 (residual matrix) and
`docs/ops/external-integrations.md` (owner setup, in order). Not production-ready until the owner items
below and there are done.

What exists, what the owner must do, and what is not ready. Checked against the build of 2026-10-30.

## The build

| Item | State |
|---|---|
| Release app bundle | `./gradlew :app:bundleRelease` → `app-release.aab`, 61 MB (R8-shrunk) |
| Release signing | **Owner action.** Create the upload key, keep it outside the repository, and set `CIRAVA_RELEASE_STORE_FILE`, `CIRAVA_RELEASE_STORE_PASSWORD`, `CIRAVA_RELEASE_KEY_ALIAS`, `CIRAVA_RELEASE_KEY_PASSWORD` in `local.properties` or the environment. Enrol in Play App Signing. Without these the release build is unsigned and cannot be installed. |
| Backend address | **Owner action.** `CIRAVA_RELEASE_BACKEND_BASE_URL` must be the hosted `https://` origin; the build refuses anything else. The developer's LAN address is never compiled into a release (checked: 0 occurrences in the release APK and bundle). |
| HTTPS only | Release network security config forbids cleartext and trusts system anchors only |
| R8 at run time | `releaseCheck` build type: identical shrinking, installable beside the debug app, for proving a release on a phone |
| targetSdk / compileSdk | 37 / 37; minSdk 28 |
| Maps key | **Owner action.** Restrict the key to the release (Play App Signing) SHA-1 as well as the debug one |
| Firebase | **Owner action.** `CIRAVA_FIREBASE_*` values for push |

## Permissions and Play declarations

| Permission | Why | Play Console declaration |
|---|---|---|
| `ACCESS_FINE_LOCATION`, `ACCESS_COARSE_LOCATION` | Sharing location with people the user chose | Location permission declaration; **no background location** (`ACCESS_BACKGROUND_LOCATION` is not requested) |
| `FOREGROUND_SERVICE_LOCATION` | Continuous sharing the user starts, with a Stop action | Foreground service declaration: *location*, with a video of the user starting it |
| `RECORD_AUDIO`, `CAMERA` | Calls, asked at the moment of placing or answering | — |
| `FOREGROUND_SERVICE_MICROPHONE`, `FOREGROUND_SERVICE_CAMERA` | A call in progress | Foreground service declaration: *microphone*, *camera* (calls) |
| `USE_FULL_SCREEN_INTENT` | An incoming call over the lock screen | Full-screen intent declaration: calling functionality |
| `POST_NOTIFICATIONS` | Safety alerts, messages, calls | — |
| `INTERNET` | — | — |
| `com.android.vending.BILLING` (added by Play Billing 8) | Cirava Plus, a subscription (docs/adr/0052) | Monetization: subscriptions `cirava_plus`, `cirava_plus_family` — **owner creates them in Play Console** |

## Policy texts and forms

| Item | State |
|---|---|
| Privacy policy | Draft `docs/privacy/privacy-policy-draft.md` — needs the owner's entity, a public URL, and legal review |
| Data safety form | Draft answers `docs/privacy/play-data-safety.md`, written from the data inventory |
| Target audience | **Not children.** No age gate exists (`docs/privacy/children-and-families.md`); select 13+ (16+ EU/UK) and do not opt into Families |
| Content rating | Questionnaire: user-to-user communication (messages, calls), location sharing with chosen people; no violence, no gambling |
| Store listing | Draft `docs/store/listing-draft.md`; screenshots to be taken from a signed release build |
| Account deletion | Required link: in-app (Account → Delete my account) and a web form or email the owner provides |

## Not ready

- **Localization.** The UI is English only and its words are written in Kotlin (about 370 `Text`
  literals and nine `*Copy` objects), not in string resources; only the app name is a resource.
  Before a second language: move copy to `strings.xml` with plurals, keep the `Copy` objects as thin
  lookups so their tests still pin the words, and check RTL layouts. Dates use pattern formatters
  (`d MMM yyyy`, `HH:mm`) that do not adapt to locale order.
- **Accessibility** beyond the automated checks: 12 screens pass "every control has a label" and
  "every target is at least 48 dp" on the phone (`infra/local/a11y-audit.mjs`); contrast, focus order
  and a TalkBack walkthrough have not been done by a person.
- **Penetration test.** Needs an external tester and a hosted staging environment.
- **Names (R11)** — partly addressed 2026-10-30: the map, conversation list and new-conversation list show
  the reader's own label or a short "Member 32c08f"; the Your location screen and circle member lists
  still show the raw account id.
- **Membership sales** (Phase 23). Built and tested against a controlled Play API; a real purchase
  needs the owner's Play Console products, license testers, a service account and a Pub/Sub topic
  (steps in docs/adr/0052). Until then the app says plans aren't on sale and charges nothing.
