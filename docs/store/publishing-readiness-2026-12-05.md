# Google Play publishing readiness, 5 Dec 2026

One checklist across listing, Data Safety, permissions, legal, signing, stability and accessibility. It is built from
`docs/ops/launch-checklist.md`, `docs/ops/final-play-readiness-2026-11-29.md`, `docs/ops/release-v7-2026-11-29.md`,
`docs/ops/terms-rollout.md` and `docs/store/*`, re-read today against the repository. It says what is **done**
(with evidence), what is **built but not yet proven**, and what **needs the owner**.

## Verdict

**Not publish-ready for production.**

- Internal testing: **GO** once the owner has a Play account. Use the v7 AAB (`D:\CiravaBackups\release-v7-51cdf49`)
  or a later build; internal testing needs no review and no Data Safety form.
- Closed testing: **ready on Cirava's side** for UGC compliance. Terms, report and block are built and the terms are
  enforced in production since 5 Dec. Still waiting on the owner: the declarations and videos, Data Safety and content
  rating (section 2).
- Production: **NO-GO** until the closed test (12 testers for 14 days) has run and the blockers in section 1 are closed.

## 1. Blockers

| # | Blocker | Why it blocks | Who |
|---|---|---|---|
| B1 | **Refresh-token sign-outs.** The fix is on branch `claude/nostalgic-lederberg-5d1edc` (`3bb735a`, V033–V034). It is not merged or deployed | A lost refresh answer signed the Xiaomi out on 4 Dec. Testers who are silently signed out stop sharing, and their circle sees them go stale. A 14-day test with this bug would mostly measure the bug | Owner: approve the merge and the deploy (that branch was not touched here) |
| B2 | **Emergency contacts without Cirava get nothing** (no SMS provider; email not wired) | The listing must not imply otherwise. The app's emergency-contact screen must say it plainly until email delivery ships (proposed ★1 in `docs/product/cirava-vs-life360.md`) | Built on branch `claude/suspicious-lalande-14dba4` (5 Dec): email to contacts, with notice and stop link. Closes when the owner merges and deploys it, after B1 |
| B3 | Play developer account, app created, Play App Signing at first upload | Nothing can be uploaded without it | Owner (US$25) |
| B4 | App-signing certificate fingerprints added to `assetlinks.json`, the Maps and Firebase key restrictions and `CIRAVA_WEBAUTHN_ORIGINS` after the first upload | Otherwise maps and passkeys fail on copies installed from Play | Owner sends the fingerprints; then me, plus a server deploy approval |
| B5 | Declarations: background location, precise location (mandatory 27 Jan 2027), foreground services (location, camera, microphone), full-screen intent; **with videos** | Review rejects without them | Owner records and submits; texts drafted in `play-requirements-2026-11-24.md` |
| B6 | Closed test: 12 testers opted in for 14 days in a row | Required before a personal account can apply for production | Owner |
| B7 | Two-person, two-phone test (`docs/ops/two-phone-test-plan.md`) on real networks | Sharing, SOS, messages and calls between two *people* have been seen only with the owner's two phones or a scripted second person | Owner and one more person |

## 2. Checklist by area

Legend: ✅ done (evidence named) · 🟡 built, not proven or not submitted · ⬜ owner · ❌ missing.

### Store listing

| Item | State | Evidence or next step |
|---|---|---|
| Name, short and full description | 🟡 | `docs/store/listing-draft.md`. Re-read before publishing. Leave out the Plus paragraph. Say nothing about texts to people without Cirava, emergency services, crash detection or end-to-end encrypted messages (`play-requirements` "must not say") |
| Icon 512 px, feature graphic | ✅ | `docs/store/graphics/` |
| Phone screenshots (2–8) | ⬜ | The map screen blocks capture (FLAG_SECURE), so take Circles, Safety, Messages, Planner, Privacy & data |
| Category, contact email, website | ⬜ | Lifestyle; the owner's public contact; `https://cirava.tail95a261.ts.net` |
| Competitive claims | 🟡 | Claims in `docs/product/cirava-vs-life360.md` are for internal planning; do not use any in the listing until re-verified, and never name Life360 |

### Data Safety form

| Item | State | Evidence or next step |
|---|---|---|
| Answers drafted row by row | 🟡 | `docs/privacy/play-data-safety.md`; summary table in `final-play-readiness-2026-11-29.md` §7. Reports, blocks and terms acceptance (V028–V032) are "App activity → other actions"; check that they are listed |
| Owner confirmations | ⬜ | "User-initiated sharing" for location and photos; the on-phone geocoder treated as a service provider; battery needs no row |
| ★1 email to contacts | 🟡 | Built on the branch (5 Dec). The data inventory, privacy policy draft and `play-data-safety.md` now name it: contacts' emails go to Brevo as a service provider, with the owner's name and email, never a location. Re-check the form when the branch is merged |
| Account deletion URL | ✅ | `/account-deletion` live; in-app deletion seen |

### Permissions justification

| Permission | Justification | State |
|---|---|---|
| `ACCESS_FINE_LOCATION` / `COARSE` | Live sharing the person starts; navigation; approximate sharing offered | 🟡 precise-location declaration drafted, ⬜ submit |
| `ACCESS_BACKGROUND_LOCATION` | Persistent sharing the person turned on, resumed after reboot (ADR 0054); prominent disclosure in the app | 🟡 drafted, ⬜ video and submission |
| `FOREGROUND_SERVICE_LOCATION` | Continuous sharing with Stop in the notification | 🟡 drafted, ⬜ video |
| `FOREGROUND_SERVICE_CAMERA` / `_MICROPHONE` | A call in progress | 🟡 drafted, ⬜ video |
| `USE_FULL_SCREEN_INTENT` | Incoming calls only | 🟡 drafted |
| `POST_NOTIFICATIONS`, `RECEIVE_BOOT_COMPLETED` | Alerts; resuming sharing the person turned on | ✅ standard |
| Manifest audit every release | ✅ | `infra/local/release-manifest-audit.mjs` passed on v7 (26 permissions, same set as v6); the Navigation SDK merges background location, so the audit must be run on every build |

### Privacy policy and terms

| Item | State | Evidence |
|---|---|---|
| Privacy policy live, linked in the app and on the listing | ✅ | `/privacy` republished 5 Dec with the reports and blocks wording (`terms-rollout.md` step 2) |
| Terms of use approved, live, accepted in the app, enforced | ✅ | `/terms` live 5 Dec; `CIRAVA_TERMS_ENFORCED=true` since 01:33 UTC; v7 asks once per launch |
| Terms seen refusing a real post on a phone | 🟡 | Not yet seen (the Xiaomi was found signed out; B1) |
| UGC: report, block, moderation | ✅ | Seen on phones 29 Nov (`trust-and-safety-verification-2026-11-29.md`); moderator wrapper installed |
| Legal reading of the privacy policy | ⬜ | Optional to publish; wise for a location app (launch checklist E14) |
| Children | 🟡 | Target audience 13+; not Designed for Families (`docs/privacy/children-and-families.md`) |

### Release signing

| Item | State | Evidence |
|---|---|---|
| Upload key, password rotated, backups | ✅ | Certificate SHA-256 `86:AB:…:D2:79`; password changed by the owner 28 Nov and checked |
| Signing secrets out of Git | ✅ | `local.properties` only; audited per release (`audit-secrets.txt`) |
| versionCode | 🟡 | 6 is used by three archives (upload only `release-v6-5597c7e` if ever); 7 is the current RC; **any new build must be ≥ 8** |
| Play App Signing enrolment | ⬜ | At first upload (B3, B4) |
| 16 KB alignment, target API 37 | ✅ | Checked on v7 |

### Crash-free and stability checks

| Item | State | Evidence or next step |
|---|---|---|
| Crash reporting | 🟡 | No crash SDK in the app (by choice: no third-party data flow). Play Console's **Android vitals** reports crashes and ANRs from Play-installed copies with no SDK. Check it daily during the closed test; target ≥ 99.5 % crash-free users (Play's bad-behaviour thresholds: 1.09 % user-perceived crash rate, 0.47 % ANR rate) |
| Pre-launch report | ⬜ | Play runs it automatically on the first closed-track upload; read it before inviting testers |
| Unit suites | ✅ at v7 | App 618/618, shared 446/446, backend 472/472 (`release-v7-2026-11-29.md`). Re-run on whatever build is uploaded |
| Instrumented suite | 🟡 | Last full run 31 Oct; individual classes since. Re-run on the Infinix (not the owner's main phone) before the closed test |
| Release lint | ✅ | 0 errors on v7 |
| Real-device soak | 🟡 | Xiaomi and Infinix ran v7; OEM power managers (HyperOS Autostart, XOS freezing) documented and explained in the app |
| Server | ✅ | Oracle A1, monitoring and alerts, nightly backups and a restore drill (launch checklist B) |
| Security testing | ❌ | No penetration test, no HawkScan (needs a StackHawk key: owner's call) |

### Accessibility

| Item | State | Evidence |
|---|---|---|
| Labels, 48 dp targets, contrast, 200 % font | ✅ | `docs/a11y/accessibility-review.md`, `ThemeContrastTest`, `LargeTextTest` |
| TalkBack walkthrough by a person | ⬜ | `docs/a11y/talkback-walkthrough.md` (30–40 min) |
| Reduced motion, largest display size, dark mode on a phone | 🟡 | Code honours them; not observed on a phone |
| New screens from this round (if built) | 🟡 | Covered by the same automated checks; to be included in the walkthrough |

## 3. Owner actions, in order

1. Approve and merge the refresh-token fix (B1), then approve its production deploy.
2. Review and approve the ★1–★4 branch (`claude/suspicious-lalande-14dba4`, B2). It deploys only after B1, because
   its migration is V035. Before that deploy, publish the updated privacy text (contacts' emails to Brevo; place
   names in arrive/leave messages) on the live `/privacy` page.
3. Create the Play developer account (US$25), create the app, upload the internal-testing AAB, accept Play App Signing,
   and send the app-signing fingerprints (B3, B4).
4. Record the videos and submit the declarations, Data Safety, content rating ("users interact", "shares location"),
   target audience (13+) and reviewer access instructions (B5).
5. Screenshots; a TalkBack walkthrough; the two-person test (B7).
6. Closed test with 12 testers for 14 days; watch Android vitals; then apply for production with a staged rollout
   (20 % first).
