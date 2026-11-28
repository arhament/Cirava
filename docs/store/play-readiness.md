# Google Play readiness (Phases 22–23, gap closure 2026-10-30)

**The steps to publish, in order and with every answer, are in `publish-checklist.md` (2026-11-02).**
This page is the technical background; rows updated 2026-11-02 where they had changed.

**Current state:** see `docs/plans/cirava-recovery-and-completion-audit.md` §9 (residual matrix) and
`docs/ops/external-integrations.md` (owner setup, in order). Not production-ready until the owner items
below and there are done.

What exists, what the owner must do, and what is not ready. Checked against the build of 2026-10-30.

## The build

| Item | State |
|---|---|
| Release app bundle | `./gradlew :app:bundleRelease` → `app-release.aab`, 61 MB (R8-shrunk) |
| Release signing | **Done** — upload key outside the repository (`D:CiravaSecrets`, backed up), set in `local.properties`; enrol in Play App Signing at the first upload |
| Backend address | **Owner action.** `CIRAVA_RELEASE_BACKEND_BASE_URL` must be the hosted `https://` origin; the build refuses anything else. The developer's LAN address is never compiled into a release (checked: 0 occurrences in the release APK and bundle). |
| HTTPS only | Release network security config forbids cleartext and trusts system anchors only |
| R8 at run time | `releaseCheck` build type: identical shrinking, installable beside the debug app, for proving a release on a phone |
| targetSdk / compileSdk | 37 / 37; minSdk 28 |
| Maps key | **Done** — restricted to `com.cirava.app` with the upload and debug SHA-1; add Play App Signing's SHA-1 after the first upload |
| Firebase | **Done** on the app (dedicated restricted key, token registered on the phone); the server needs the service-account key |

## Permissions and Play declarations

| Permission | Why | Play Console declaration |
|---|---|---|
| `ACCESS_FINE_LOCATION`, `ACCESS_COARSE_LOCATION` | Sharing location with people the user chose | Location permission declaration. **Background location is now requested** (2026-11-28, docs/adr/0054) for continuous sharing the person turned on: needs Play's background-location declaration and video, see `play-requirements-2026-11-24.md`. (Earlier: `ACCESS_BACKGROUND_LOCATION` is not requested) |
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
| Privacy policy | Published by the server at `/privacy` (`infra/selfhost/site`), linked from Privacy & data; legal review still advised |
| Data safety form | Draft answers `docs/privacy/play-data-safety.md`, written from the data inventory |
| Target audience | **Not children.** No age gate exists (`docs/privacy/children-and-families.md`); select 13+ (16+ EU/UK) and do not opt into Families |
| Content rating | Questionnaire: user-to-user communication (messages, calls), location sharing with chosen people; no violence, no gambling |
| Store listing | Draft `docs/store/listing-draft.md`; screenshots to be taken from a signed release build |
| Account deletion | In-app (You → Account & security → Delete my account) and the web page `/account-deletion` |

## Not ready

- **Localization.** English only. 757 string resources now; 747 literals (mostly the `*Copy` objects) are
  still in Kotlin (`docs/ops/release-readiness.md`).
  Before a second language: move copy to `strings.xml` with plurals, keep the `Copy` objects as thin
  lookups so their tests still pin the words, and check RTL layouts. Dates use pattern formatters
  (`d MMM yyyy`, `HH:mm`) that do not adapt to locale order.
- **Accessibility** beyond the automated checks: 12 screens pass "every control has a label" and
  "every target is at least 48 dp" on the phone (`infra/local/a11y-audit.mjs`); contrast, focus order
  and a TalkBack walkthrough have not been done by a person.
- **Penetration test.** Needs an external tester and a hosted staging environment.
- ~~Names (R11)~~ Done 2026-10-30 (ADR 0053): optional display names; no screen shows a raw account id.
- **Membership sales** (Phase 23). Built and tested against a controlled Play API; a real purchase
  needs the owner's Play Console products, license testers, a service account and a Pub/Sub topic
  (steps in docs/adr/0052). Until then the app says plans aren't on sale and charges nothing.
