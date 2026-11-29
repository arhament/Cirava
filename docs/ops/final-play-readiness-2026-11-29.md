# Final Play readiness: release candidate from `5597c7e`, 29 Nov 2026

**Recommendation: GO for internal testing** with the `5597c7e` AAB once the owner has a Play account; **NO-GO for
closed testing or production** until Play's user-generated-content rules are met (report, block, terms: section 9).
The first candidate of the day, from `ac1bde7`, had a sharing defect found during this audit (V-D7); it was fixed,
merged on the owner's yes, rebuilt as `5597c7e` and seen working on the phone. Nothing was uploaded, published,
submitted or declared.

> **Revised 10:30 UTC.** Sections 1–6 below were first written for `ac1bde7`; section 0 records the rebuilt
> candidate, which replaces it. The `ac1bde7` archive is kept for the record and must not be uploaded.

## 0. The candidate to use: `5597c7e`

| | |
|---|---|
| Source | `master` = `5597c7e8e10cd9e7db7f1935d2b749b8acfc35d3` (`ac1bde7` + V-D7's fix, fast-forwarded on the owner's yes); clean tree; bundle `D:\CiravaBackups\cirava-rc-v6-5597c7e.bundle` |
| Built | 29 Nov 2026 09:48–09:59 UTC, `:app:clean` then `:app:bundleRelease :app:assembleRelease` |
| Archive | `D:\CiravaBackups\release-v6-5597c7e\` with `SHA256SUMS`, audits, permissions |
| AAB | `cirava-1.0-6.aab`, 62,775,697 bytes, SHA-256 `b6c4d4547fc2664a9eb285b3f8e315e74b86757d8bcfcd0db9e2fa819927f5dc` |
| APK, same build | `cirava-1.0-6.apk`, 114,275,488 bytes, SHA-256 `ce047c42be2334036469f4c2d5c2e8ca319e624e6083f60c314504f7846b9cca` |
| Mapping | `mapping.txt.gz`, SHA-256 `2b85fd5878df6b3beb5253cf1815ff4b5108d52663ff18f3dc23520ac166a5de` |
| Identity | `com.cirava.app`, 1.0, versionCode 6, targetSdk 37 |
| Signing | AAB `jar verified`, CN=Cirava, SHA-256 `86:AB:C2:57…D2:79`; APK v2, same certificate |
| Audits | Manifest audit ok; APK audit 11 PASS, 0 other; no password in the AAB or APK; 16 KB alignment verified; the same 25 permissions as `ac1bde7` |
| Tests on `5597c7e` (fresh, JUnit files) | Release lint 0 issues; app 608/608; shared 446/446; backend 432/432 |
| Versus `ac1bde7` | DEX files and the baseline profile differ (R8 re-optimizes after the policy change); the permissions and the manifest audit are the same |
| Installed | Both phones, 10:00 UTC, data kept, signed in |
| **V-D7 on the phone** | Xiaomi left untouched on its home screen from 10:00:33 (USB-powered, so Android's Doze does not apply; a phone on battery is not yet measured). The server received its position at 10:00:20, **10:09:55** and **10:19:53** (**10:29:55**; ended there): one point every ten minutes, as designed. On `4caa2b2` the same phone sent nothing for 66 minutes |
| Regression on the Infinix | Arham "updated 47s ago" (the background upload), battery "100%, charging"; person screen "Until you stop"; recent places since the grant, three stops with times and lengths; Message opens Cirava's conversation (nothing typed); Call present (not placed) |
| Regression on the Xiaomi | Signed in; map with Tehmina and her battery; person screen with "Battery 65%, charging", "Until you stop", recent places from the grant's start; Message opens Cirava's conversation (nothing typed), Call present (not placed); pause 10:31:26 removed the owner's point from the server within seconds, resume sent one at 10:31:42; sharing left on as found. Profile photo: the row shows "Add a photo"; no photo set this time (it was set, seen and removed on the identical feature code this morning). Tehmina reads "Aging" whenever the Infinix is in the background: XOS freezes Cirava there (known limit) |


Classification used in section 7: **Verified complete** · **Implemented, not externally configured** · **Owner
action required** · **Not implemented** · **Blocked or unverified**.

## 1. Source

| | |
|---|---|
| Repository | `D:\AndroidProjects\Cirava`, branch `master`, commit `ac1bde7c0b97b135daa9f53bc1a7450374b26593`, clean tree before and after the build |
| Since the last device-tested APK (`4caa2b2`) | One commit, `ac1bde7`: a report file only. No code |
| Git bundle | `D:\CiravaBackups\cirava-rc-v6-ac1bde7.bundle` (3,530,401 bytes; head `master` = `ac1bde7`; `git bundle verify` ok) |
| Dependencies | No dependency change since the last OSV scan (2d9742a: 413 shipped packages, 0 known vulnerabilities); the only build-file change since is the versionCode line |

## 2. Automated tests (fresh, on `ac1bde7`, read from the JUnit files)

| Suite | Result |
|---|---|
| Release lint (`:app:lintRelease`) | 0 issues |
| App unit (`:app:testDebugUnitTest`) | 608 / 608 |
| Shared (`:shared:test`) | 445 / 445 |
| Backend (`:backend:test`, PostgreSQL + Redis in containers) | 432 / 432 |
| Release audits | `release-manifest-audit.mjs` ok (APK); `release-apk-audit.mjs` 11 PASS, 0 fail |
| 16 KB alignment | 16 native libraries, `zipalign -c -P 16`: verification successful |
| Instrumented | **Not run**: they install debug and test packages, which this audit must not put on the owner's primary phone |
| HawkScan, penetration test | **Not run**: no StackHawk key; no tester |

## 3. Release AAB

| | |
|---|---|
| Archive | `D:\CiravaBackups\release-v6-ac1bde7\` |
| AAB | `cirava-1.0-6.aab`, 62,775,868 bytes, SHA-256 `b5f27c91593783b81395c8845e0ff1e2ebeb56655cbe76c2c3fe750311c6591b` |
| APK, same build | `cirava-1.0-6.apk`, 114,275,488 bytes, SHA-256 `fcf88b6c492056bdd0c0a7afa42c990281c86e0145c0fd7c36d7985d53683b8a` |
| Mapping | `mapping.txt.gz`, SHA-256 `cadf084ed2c663fe457628ee421431856aa6fd1c5dccd999e0cde6904ec075dc` (also inside the AAB) |
| Built | 29 Nov 2026, 04:02–04:28 UTC; `:app:clean` then `:app:bundleRelease :app:assembleRelease`; AGP 9.4.0, Gradle 9.6.0, Kotlin 2.2.10, JDK 25 (Android Studio JBR) |
| Identity | `com.cirava.app`, versionName 1.0, **versionCode 6**, minSdk 28, targetSdk 37 |
| Evidence | `SHA256SUMS`, `EVIDENCE.txt`, `audit-apk.txt`, `audit-manifest-apk.txt`, `audit-secrets.txt`, `permissions-apk.txt`, `permission-strings-aab-manifest.txt` beside the files |
| Supersedes | `release-v6-4c23864` (28 Nov), also versionCode 6 and never uploaded. **Only one versionCode-6 bundle may ever be uploaded**; the next build that goes to Play should be the one with V-D7's fix, as versionCode 6 or 7 |

Pre-build checks: release signing read from `local.properties` (never in Git); release backend
`https://cirava.tail95a261.ts.net` (HTTPS enforced by the build; the developer's LAN address cannot reach a release);
cleartext refused in release; R8 on with the project keep rules unchanged since they were proven on a phone (8ec45fe);
no test image, account or developer address in the APK (audit); the signing password in none of the decompressed AAB
or APK contents.

## 4. Signing

| | |
|---|---|
| AAB | `jarsigner -verify`: jar verified. Signer CN=Cirava, O=Cirava, C=PK |
| APK | Signature scheme v2, same certificate |
| Certificate | SHA-256 `86:AB:C2:57…D2:79`, 4096-bit RSA, SHA384withRSA: the upload key, unchanged since the 28 Nov password change |
| Play App Signing | Not started (owner). On the first upload Google keeps the app signing key and this key becomes the upload key; the *app signing* certificate's SHA-1 and SHA-256 must then be added to `assetlinks.json`, the Maps and Firebase key restrictions and `CIRAVA_WEBAUTHN_ORIGINS`, or maps and passkeys fail on Play-installed copies |

Manifest: the APK requests 25 permissions, all present in the AAB's manifest, including `ACCESS_FINE_LOCATION`,
`ACCESS_COARSE_LOCATION`, `ACCESS_BACKGROUND_LOCATION`, `FOREGROUND_SERVICE_LOCATION`, `_CAMERA`, `_MICROPHONE`,
`USE_FULL_SCREEN_INTENT`, `POST_NOTIFICATIONS`, `RECEIVE_BOOT_COMPLETED`. No storage, contacts, SMS or phone-state
permission.

## 5. Device regression

| Check | Result |
|---|---|
| Release APK of this build on the phones | **Partly blocked.** Installed on the Infinix 04:36 UTC (data kept). The Xiaomi's USB connection closed during its install (the app stayed on `4caa2b2`), and from 09:39 UTC **neither phone is connected**; not retried blind |
| Equivalence with what was tested | This APK's contents equal the device-tested `4caa2b2` APK in 1,812 of 1,814 entries. The two others: `version-control-info.textproto` (the commit) and `classes3.dex`, where in two places a discarded-result null check is `Object.getClass()` instead of `Long.longValue()` (R8, clean against incremental build) plus the DEX header's checksum and hash. Same behaviour |
| What `4caa2b2` passed on both phones today (`docs/ops/map-first-real-device-verification-2026-11-29.md`) | Sign-in kept, circles, map and markers, battery and charging both ways, person screen, recent places only since the grant, profile photo set / seen / removed, durations equal to the server, "until" line, pause removing the point and resume, stale at 30 minutes, Message and Notifications entry points |
| **New defect found (V-D7)** | With `4caa2b2` installed and Cirava in the background, the owner's Xiaomi sent **no position for 66 minutes** (03:25:46 → 04:34) although its sharing service was running in the foreground with location access. Opening the app gave a fix and an upload at once. Cause: the continuous-sharing plans ask Android to drop fixes that moved less than 25 m (10 m walking), so a still phone gets none; the 10-minute "send anyway" rule is evaluated only when a fix arrives; and because movement is classified from fixes, a person who stops walking or parks stays on that plan. Their circle sees them **Stale while sharing**. Fixed on `fix/stationary-sharer-updates` (no distance filter; still phones on balanced power every 2 min, thinned to one upload per 10 min), unit-tested; **not yet seen on a phone** |
| Not re-run today | Call (another person's account), expiry on a real account, three-person grouping, several recipients |

## 6. Production and backend compatibility

| | |
|---|---|
| Live | Backend `c21cc02` since 29 Nov 02:44 UTC, migrations to V027, `/health/ready` 200; production profile, push by Firebase, email by Brevo, assistant none, SMS none, billing provider none (not enforced) |
| Against this build | The backend code of `ac1bde7` is identical to `c21cc02`: nothing to deploy. This app sends the battery fields the live server accepts (it rejects unknown fields, so order matters: server first, as was done) |
| Older apps | Read the new server's extra fields without trouble (seen with `394f593` against it this morning) |
| Rollback | `prebuilt/app.prev-e004dea`; dump `cirava-20261129T024255Z.dump` |
| Privacy page | Live, dated 29 Nov 2026, matches the repository; account-deletion page live and matching |

## 7. Play requirements

| Area | State | Detail |
|---|---|---|
| Target SDK | **Verified complete** | 37 (new apps need 36 since 31 Aug 2026) |
| 16 KB pages | **Verified complete** | All native libraries aligned in the zip (ELF alignment checked on earlier candidates; libraries unchanged) |
| Privacy policy URL | **Verified complete** | `https://cirava.tail95a261.ts.net/privacy`, live, covers location (continuous and background), photos, battery, recent places, geocoder; linked in the app |
| Account deletion | **Verified complete** | In the app and `https://cirava.tail95a261.ts.net/account-deletion` |
| Data Safety form | **Owner action required** | Answers in `docs/privacy/play-data-safety.md` (updated 29 Nov: photos added). Owner to confirm the rows marked below and submit |
| Background location declaration + video | **Owner action required** | Text drafted in `docs/store/play-requirements-2026-11-24.md`; the video must be recorded on a phone. **Record it after V-D7 is fixed**: today's build stops updating a still phone |
| Precise-location declaration | **Owner action required** | Drafted; mandatory 27 Jan 2027 |
| Foreground-service declarations (location, camera, microphone) + videos | **Owner action required** | Drafted; two videos to record |
| Full-screen intent | **Owner action required** | Declared for incoming calls; text drafted |
| App access for reviewers | **Owner action required** | Instructions drafted (email code, no password). Risk: a reviewer must receive the code by email; Google may ask for a ready account. Consider a reviewer address the owner can read |
| Content rating questionnaire | **Owner action required** | Answers drafted; must now include **user-generated photos** |
| **User-generated content policy** | **Not implemented** | Play requires, for content other users see (messages, names, photos; private circles are not exempt): terms users accept before posting, an in-app way to **report** content and users, and **blocking** for 1:1 features such as direct messages. Cirava has none of the three. Read from Google's UGC policy page on 29 Nov |
| Store listing, screenshots, feature graphic, icon | **Implemented, not externally configured** | Text `docs/store/listing-draft.md`; icon and feature graphic in `docs/store/graphics`; phone screenshots still to take (map screens block capture) |
| Google Maps keys and quotas | **Verified complete (28 Nov)** | App key limited to its 3 APIs and the package/certificate; daily caps; budget alert; not changed today. Needs the Play app-signing certificate added after the first upload |
| Firebase push | **Verified complete** | Live server `push=fcm`; delivery measured on the Xiaomi 24 Nov. Same certificate caveat after Play signing |
| WebRTC / TURN | **Verified complete** for the relay (server checks); calls passed between the phones on 28 Nov | Not re-run today |
| SMS | **Not implemented** (by choice) | No provider; the app says people without Cirava get no text |
| AI assistant | **Not implemented** (off) | Provider none; re-answer Data Safety before turning it on |
| Google Play Billing | **Implemented, not externally configured** | Provider none, not enforced: everything is free; no product in Play. Answer "no digital purchases" |
| Signing / Play App Signing | **Owner action required** | Upload key verified; enrolment at first upload; then send the app-signing certificate fingerprints |
| Developer account, closed test (12 testers × 14 days) | **Owner action required** | US$25; then the closed test before production |
| Accessibility | **Blocked or unverified** | Automated checks done in October; the TalkBack walkthrough is the owner's (`docs/a11y/talkback-walkthrough.md`) |
| Localization | **Not implemented** (accepted) | English only |

### Data Safety: what to declare, and what the owner must confirm

Checked against the live privacy policy, the server's tables (`docs/privacy/data-inventory.md`) and the code.

| Data type | Declare | Why | Owner confirms |
|---|---|---|---|
| Location: precise and approximate | Collected, not shared, optional; app functionality | Sharing, recent places (1 day), places, trips | That sharing it with the circle the person chose is *user-initiated sharing*, which Play does not count as "shared" |
| Personal info: name | Collected, optional | Display name; emergency contacts' names | — |
| Personal info: email | Collected, required | Sign-in codes; emergency contacts | — |
| Personal info: phone number | Collected, optional | Emergency contacts | — |
| **Photos** | **Collected, optional; app functionality** | Profile photo, re-encoded by the server, seen by the person's circles | That it is not "shared" (user-initiated) |
| Messages: in-app | Collected, optional | Messages | — |
| App activity: interactions, other UGC, other actions | Collected | Sign-ins, who viewed your location or recent places; plans; drive summaries | — |
| Device or other IDs | Collected, required | Install id, push token | — |
| Battery level | Not a Play data type | Sent with each position under the same grant; in the privacy policy | That no row is needed |
| Purchase history | **No** while Plus is not on sale | Billing provider none | — |
| Encrypted in transit | Yes | HTTPS only | — |
| Deletion | Yes, in app and on the web | — | — |
| Providers (not "sharing") | Firebase, Brevo, Google Maps Platform, the Android geocoder, hosting, TURN | — | **The geocoder**: positions of people the viewer may see go, rounded, to the phone's geocoder (Google Play services). Confirm it is treated as a service provider, not sharing |

## 8. Owner actions, in order

1. ~~V-D7~~: done (merged, rebuilt as `5597c7e`, seen on the Xiaomi).
2. Decide how to meet the UGC policy: terms of use (legal text), report and block in the app. I can build report and
   block; the terms are yours to write or approve.
3. Reconnect both phones by USB for the regression of the final build.
4. Play developer account (US$25), create the app, Play App Signing at first upload; send the app-signing certificate
   fingerprints.
5. Record the videos (background location, location foreground service, a call); submit the declarations, Data Safety,
   content rating; reviewer access.
6. Screenshots; TalkBack walkthrough; optional legal reading of the privacy policy.
7. Closed test: 12 testers for 14 days, then apply for production.

## 9. Known limitations and risks

- **V-D7:** fixed in `5597c7e` and seen on the Xiaomi while charging over USB. Not yet measured: a still phone on
  battery overnight (Android's Doze can space background work), and the battery cost of a fix every two minutes.
- **UGC policy (blocking for review):** no report, block or terms.
- OEM power managers: XOS froze Cirava with its foreground service running; the app now explains and links the
  setting, but only the phone's owner can change it.
- versionCode 6 is used by two archived bundles; only one may be uploaded.
- Single production server on Oracle's free tier behind Tailscale Funnel; backups and monitoring in place; no
  penetration test; HawkScan not run.
- Messages are not end-to-end encrypted (said in the listing rules).
- `ac1bde7`'s archive also carries versionCode 6: never upload it.

## 10. Recommendation

**GO for internal testing** with `release-v6-5597c7e\cirava-1.0-6.aab`, after the owner's explicit approval and once a
Play account exists (internal testing has no review and needs no Data Safety form). **NO-GO for closed testing and
production** until report, block and terms of use exist and the declarations, videos and Data Safety form are
submitted by the owner. Do not upload `release-v6-ac1bde7` or `release-v6-4c23864`.
