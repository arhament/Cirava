# Cirava — recovery and completion audit

Started 2026-10-28, after the development machine's Windows installation was replaced. Everything
below was established on this machine from the repository and from commands actually run; where
something is carried from an earlier document rather than re-run, it says so.

Status vocabulary: **Implemented and verified** · **Implemented, targeted tests passed** ·
**Implemented but integration incomplete** · **Partially implemented** · **Not implemented** ·
**Blocked by external dependency** · **Not yet verified**.

---

## 1. Recovery

| Item | Finding | Evidence |
|---|---|---|
| Repository | `D:\AndroidProjects\Cirava` (the former `E:` drive is now `D:`) | directory listing |
| Branch / HEAD | `master` at `aff09b8` — *Phase 18-C backend: emergency contacts reach people…* | `git log`, `.git/HEAD` |
| Integrity | `git fsck --no-dangling` reports nothing; working tree clean | run 2026-10-28 |
| Historical checkpoints | `cf72632`, `6d83538`, `1be765a`, `4ea584b`, `5cd9c6a`, `aff09b8` all present, in that order | `git log --oneline` |
| Work after `aff09b8` | **None found.** Reflog ends at `aff09b8` (2026-10-17 16:14 +0500); no stash, no tags, no untracked source | reflog, `git status`, `git stash list` |
| Remotes | **None configured.** The repository has never had an off-machine copy | `git remote -v` empty |
| Backup made | `D:\CiravaBackups\cirava-aff09b8-2026-10-28.bundle` (`git bundle verify`: okay) | run 2026-10-28 |
| Gradle cache | `D:\GradleHome` survived (2.1 GB, wrapper 9.6.0, AGP 9.4.0 artifacts) | listing |
| Docker data | `E:\DockerData` did not survive and no `D:\DockerData` existed. The old local database held only test data; nothing to preserve | listing |
| Stale build outputs | `build/`, `app/build`, `shared/build`, `backend/build` held incremental state with `E:\` paths and broke dexing (`this and base files have different roots`). **Moved**, not deleted, to `D:\CiravaBackups\stale-build-outputs` | build1.log |
| JVM crash replays | 19 `replay_pid*.log` files (~80 MB) in the repo root, git-ignored, from earlier out-of-memory compiler crashes. Left in place | listing |
| Debug signing key | **Lost** with the old `C:` profile. A new `~/.android/debug.keystore` was generated (SHA-1 `4B:E8:49:85:D5:EE:00:07:F0:5E:65:8F:A1:45:8A:11:3A:61:9A:68`). The Maps key's Android restriction must gain this fingerprint — **owner action** | keytool |

**Recovery uncertainty:** none about the source. The only unrecoverable assets are the old debug
keystore (consequence above) and whatever lived only in the old local Postgres volume (test data).

**Recommendation that is not optional in spirit:** this repository has no remote. One disk failure
loses all of it. Add a private remote (or at minimum keep refreshing the bundle in `D:\CiravaBackups`
and copying it off the machine).

## 2. Environment (rebuilt 2026-10-28)

| Component | State | Evidence |
|---|---|---|
| Machine | i5-1135G7, 4C/8T, **7.7 GB RAM**, C: 99 GB (39 free), D: 138 GB (119 free) | CIM queries |
| Network | ~80 KB/s download measured — the dominant constraint on setup time | timed curl |
| Git | 2.56.0.windows.3 (winget, official) | `git --version` |
| JDK | Android Studio JBR **25.0.3** (`JAVA_HOME`, user scope) | `java -version` |
| Android Studio | 2026.2.1.8 (winget, official) | install log |
| Android SDK | `D:\Android\Sdk` (`ANDROID_HOME`): cmdline-tools 23.0, platform-tools 37.0.1, `platforms;android-37.0`, `build-tools;37.0.0` | sdkmanager |
| Gradle | wrapper 9.6.0 on JBR 25; `GRADLE_USER_HOME=D:\GradleHome` | `gradlew --version` |
| Node | 24.22.1 (for `infra/local/*.mjs`) | `node --version` |
| Docker Desktop | 4.97.0, engine 29.9.2 running, VM disks on `D:\DockerData`. Needed `hypervisorlaunchtype auto`, the WSL runtime, and a stuck Windows cumulative update (KB5066791) to finish before the WSL component installed | `docker info`, Setup event log |
| `local.properties` | `sdk.dir` repointed to `D:\Android\Sdk`; previous file kept at `D:\CiravaBackups\local.properties.bak-2026-10-28` (outside the repo — it holds the Maps key) | |
| Firewall | Not yet configured for the new JBR path. `infra/local/README.md` documents a program-scoped rule for the JBR `java.exe` | — |

## 3. Device

| Check | Result |
|---|---|
| Connection | USB, `adb devices -l` → `cepjfe5dz9baorjn device product:tanzanite_global model:24117RN76G` — authorized |
| OS | Android 15 / API 35, HyperOS `OS2.0.209.0.VOGMIXM` |
| Network | `wlan0` 192.168.18.142/24, same subnet as the PC (192.168.18.50) |
| adb reverse / forward | both empty — no USB tunnelling |
| Backend reachability | `nc -w 3 192.168.18.50 8080` timed out — expected: backend not running yet |
| Previous install | `com.cirava.app` from 2026-10-17, signed with the lost key. Uninstalled with the owner's approval (2026-10-28) so the new build can be installed |

## 4. Build and test baseline on the recovered tree (`aff09b8`)

| Gate | Result | Evidence |
|---|---|---|
| `:shared:compileKotlin :backend:compileKotlin :app:assembleDebug` | **BUILD SUCCESSFUL** (after moving stale outputs) | `D:\CiravaBackups\build2.log` |
| `:shared:test` | **431 tests, 0 failures, 0 errors, 0 skipped** | JUnit XML in `shared/build/test-results/test` |
| `:app:testDebugUnitTest` | **420** at `aff09b8`; **435, 0 failures** after R1/R3/R4/R5/R7 | JUnit XML in `app/build/test-results/testDebugUnitTest` |
| `:backend:test` | **327 tests, 0 failures, 0 errors, 0 skipped** (2026-10-28, after R2/R6/R8/R10/R12/R13; first run on this machine) | JUnit XML in `backend/build/test-results/test` |
| Instrumented (Xiaomi) | **175 started, 166 passed, 0 failed, 9 skipped by design** at `1be756e` (2026-10-29); offline gate fully passed | TESTING.md "Phase 18 gate" |
| Release / R8, lint | lint **No issues found** (after fixing 2 warnings); release **R8-minified, 58.8 MB, unsigned** (no release keystore) — 2026-10-29 | TESTING.md "Lint and release" |

The counts exceed the Phase 17 closeout (416 / 413) by the Phase 18 tests added since.

## 5. Defects found by this audit

Each was found by tracing a path end to end, not by reading one method.

| # | Defect | Severity | Status |
|---|---|---|---|
| R1 | **The phone never reads server safety state.** `SafetySyncGateway.state()` is implemented and has no caller in `app/src/main`. An audience member's Safety screen shows only alerts *their own* phone created; a push for somebody else's alert opens a detail screen that looks the alert up locally and finds nothing. Server-side outcomes — a session completed by arrival (18-A/18-B), a miss observed by the sweep — never reach the subject's phone. | High | **Fixed on Android**: `SafetyService.syncFromServer` merges server state (server ids adopted, unsent work re-sent, nothing deleted for being absent); `SafetySync` runs it on foreground and on every safety wake-up, before deadlines are evaluated. 7 JVM tests in `SafetySyncFromServerTest`. Device verification pending |
| R2 | **One missed check-in could raise two alerts.** The sweep raises `MissedCheckIn` under a server id; the subject's phone raises one under its own id when it next evaluates the deadline. `raiseAlert` was idempotent on the alert id only and `safety_alerts.session_id` had no uniqueness, so the circle and every emergency contact were told twice. | High | **Fixed in backend** (raise is idempotent per session; `V018` partial unique index; `SafetyFlowTest` case) — backend suite run pending Docker |
| R3 | **Arrival-watching has no Android caller.** `StartSafetySessionRequest.destinationPlaceId` / `tripId` exist and the server acts on them, but `BackendSafetySyncGateway.publishSession` never sends them, `SafetyService.start` has no parameter for them, and `StoredSafetyCodec` drops `SafetySession.watching`. 18-A and 18-B therefore cannot be reached from the app. | High | **Fixed for saved places**: the check-in form offers "End it when I arrive" with the person's saved places; the id is sent, the codec persists `watching` (version 2, version 1 still read). Watching a *trip* still has no Android entry point |
| R4 | **A privacy statement that is false.** The check-in screen says the note "Stays on this phone"; the gateway uploads it and the server returns it to the audience. | Medium (trust) | **Fixed**: copy now says the chosen circle can read it |
| R5 | **No Android emergency-contact surface.** `/v1/safety/contacts` (list, add, edit, reorder, delete, verify, answer) has no client and no screen. | High (18-C) | **Fixed**: `BackendEmergencyContactsGateway` + `EmergencyContactsViewModel` + `EmergencyContactsScreen` (Safety settings → Emergency contacts): add, edit, remove, reorder, ask to confirm, answer requests. Only server-confirmed rows are shown; unreachable is never an empty list; "agreed" only when Verified. 7 JVM tests. Device check pending |
| R9 | **A contact who uses Cirava but has no phone is never reached.** `escalate` records them `AwaitingRemoteCapability` and says they are "reached by push through the existing fan-out" — but that fan-out wakes only the circle, and nothing lets a non-member read the alert. | High | **Fixed** (2026-10-29): a linked contact gets a `Sent` delivery and an `EmergencyContactAlert` wake-up in one transaction; `GET /v1/safety/contact-alerts` shows only alerts they were named for, only while still listed; the phone announces each open one once as an urgent notification (`EmergencyContactAlert` event, no circle) and lists it on the contacts screen. **Verified on the live LAN backend** with `infra/local/contact-alert-validation.mjs`: delivery `Sent`, wake-up dispatched, the phone read `/contact-alerts`. **Verified on the Xiaomi** (2026-10-29 16:06): with notifications allowed and Cirava in front, both alerts arrived as in-app banners ("Someone who listed you asked for help"), the same foreground rule circle alerts follow (ADR 0016); Open landed on Emergency contacts → "People who listed you". The background tray path is unexercised, because without FCM nothing wakes a backgrounded phone. **Limit:** without FCM credentials there is no real push, so a contact is told only when they next open Cirava |
| R10 | **A verification request could never be answered.** `requestVerification` set `Pending` and told nobody; no route let the contact see it. | High | **Fixed**: outbox event → `PushKeys.TARGET_CONTACT_REQUEST` wake-up for exactly the person asked; `GET /v1/safety/contact-requests`; answered from the contacts screen. Backend test |
| R11 | **People have no names.** Accounts carry no display name; circle members are shown by raw account id. Requests are named by shared circle ("Someone in Family") until profiles exist. | Medium (product) | Open — needs a profile/name decision |
| R12 | The `answer` route returned the owner's notes (phone, email) to the contact. | Low | **Fixed**: stripped. Backend test |
| R13 | **Deleting an account failed if anyone had listed it as an emergency contact.** V017's `ON DELETE SET NULL` violated V017's own CHECKs; the intended `unlinkAccount` had no caller. Found by the first backend run on this machine (49 cascading failures). Blocks Phase 21 deletion. | High | **Fixed**: V019 `BEFORE DELETE` trigger removes contacts that would reach nobody and unlinks the rest to `Unverified`. Backend test |
| R14 | **Copy that overclaims, found on the device** (2026-10-29): emergency contacts said phone-only contacts are "told" with no SMS provider, and that app users "can be reached in the app" (R9 says otherwise); Safety settings still said notes stay on the phone (R4 was half-fixed) and that only the phone notices a miss; the circle screen still says location sharing arrives "with the Cirava service — not yet". | Medium (trust) | **Fixed and verified on the Xiaomi** (build installed 2026-10-29 15:33 over wireless debugging; text read back from the device) except the circle-screen line (open). `2f9fc2b` |
| R15 | The subject's own missed-check-in notification still says "Cirava can't reach $circle from this phone yet — tell them yourself". With a backend, the server has already told them. | Medium (trust) | **Fixed**: now "Open Cirava to see whether $circle was told, and confirm you're okay" — the alert screen shows per person who was told. `NotificationServiceTest` updated (it had pinned the false sentence) |
| R16 | **A malformed watch id was silently dropped.** The store keeps watched place/trip ids as UUIDs and turned anything else into "watches nothing": the check-in started, arrival could never end it, and the person would be reported missed after arriving. Found by the 18-E test. | High | **Fixed**: `startSession` refuses it (400). `SafetyFlowTest` case |
| R6 | **Safety events woke nobody.** `PushFanOut.plan` handled only `Conversation`, `Circle` and `Invitation` aggregates, so every `SafetyAlert` / `SafetySession` outbox event was dispatched to no device: a help request was stored, marked `Sent`, and no phone was woken to read it. | Critical | **Fixed in backend**: new `PushKeys.TARGET_SAFETY`, planned for the circle's active members plus the subject; `PushFlowTest` case. Backend suite run pending Docker |
| R7 | **A corrupted flag byte in the safety store read as valid.** `readBoolean` accepts any non-zero byte. Found by the existing flipped-byte test once fixtures moved. | Low | **Fixed**: strict 0/1 flags |
| R8 | **A phone offline at the deadline could alarm the circle about a check-in already completed** (by arrival or from another device): the server accepted a `MissedCheckIn` for a session it knew had ended well. | High | **Fixed in backend**: such a raise is refused (409); the phone closes its unsent alert on next sync. `SafetyFlowTest` case |

## 6. Phase matrix

Phases 1–17 are carried from `docs/plans/phase-1-23-completion-audit.md` (taken at `4c734ef`) and the
gap closures at `cf72632`/`6d83538`; the unit suites above re-verify their JVM tests on this tree. Device
and backend gates for them have **not** been re-run here yet.

| Phase | Area | Android | Backend | DB | Status on this tree |
|---|---|---|---|---|---|
| 1–2 | Foundation, UI system | built | — | V001 | Implemented, targeted tests passed |
| 3 | Identity, email, sessions | built | built | V002 | Implemented, targeted tests passed (backend suite pending) |
| 3/17 | Passkeys | built | built | V002 | **Blocked by external dependency** — HTTPS RP host, `assetlinks.json`, release signing |
| 4 | Circles | built | built | V003 | Implemented, targeted tests passed |
| 5, 12 | Location engine, cloud, realtime | built | built | V005 | Implemented, targeted tests passed |
| 6, 13 | Maps, Places | built | — | — | Implemented; **Maps key needs the new debug SHA-1** (owner) |
| 7 | Notifications / FCM | built | built | V004 | Implemented; FCM needs owner credentials for real push |
| 8 | Safety foundation | built | built | V012 | Implemented but integration incomplete — **R1, R2** |
| 9, 17 | Driving, activity | built | built | V014 | Implemented, targeted tests passed |
| 10, 16 | Messaging + sync | built | built | V011/V013 | Implemented (gap B closed at `cf72632`); offline gate steps 6–8 **not yet verified** since the fix |
| 11 | Backend infrastructure | — | built | all | Implemented; suite pending Docker |
| 14 | Navigation, trips, ETA | built | built | V006/V009 | Implemented, targeted tests passed |
| 15 | Gatherings, planner | built | built | V007/V008/V010 | Implemented, targeted tests passed |
| 17 | Automation + fact producers | built | built | V015 | Implemented (gap C closed, hardware-verified at `6d83538`) |
| 18 | SOS / help request | built | built | V012 | Implemented but integration incomplete — R1 |
| 18 | Check-in arrival / trip arrival (18-A, 18-B) | **not wired** | built | V016 | Implemented but integration incomplete — R3 |
| 18 | Emergency contacts (18-C) | **absent** | built | V017 | Partially implemented — R5; SMS **blocked by external dependency** (no provider account) |
| 18 | Route deviation (18-D) | absent | absent | — | Not implemented |
| 18 | Safety automation actions (18-E) | absent | absent | — | Not implemented |
| 19 | AI assistant + tools | built (screen, gateway) | built (7 tools, loop, confirm, audit) | V021 | Implemented and tested (backend 352/352, app 451/451); provider **blocked by external dependency** (no key; cost needs owner approval); no real provider call made; device: entry and not-set-up state verified, answered conversation not (needs a key) |
| 20 | Voice / video | built (WebRTC, call screen, presence) | built (calls, signalling, state) | V022 | Implemented and tested (backend 363/363, app 463/463); **device-verified** phone↔browser on one Wi-Fi, audio and video, both directions; TURN **blocked by external dependency** (no relay service); push ringing unverified (no FCM) |
| 21 | Privacy centre, export, deletion | built (Privacy & data: counts, download, trail deletion) | built (export, summary, proven purge, outbox retention) | — | Implemented and tested (backend 370, app 467); deletion proven column-by-column (10 leaks fixed); **device-verified** summary, download to Downloads, trail deletion; policy, Play data-safety and children review are **drafts awaiting owner and legal review**; age gate is an owner decision, not built |
| 23 | Premium / monetization | Plus = assistant + more than 3 automations; safety never gated; server verifies every purchase with Play, binds it to the account, acknowledges it; grace, cancel-until-expiry, hold; family plan (6 in one owned circle); RTDN re-reads Play; enforcement off by default (ADR 0052) | 12 backend tests with a controlled Play API, 8 app tests | — | Implemented; **real purchase not tested** — needs Play Console products, license testers, service account, Pub/Sub (owner) |
| 22 | Production / Play readiness | release build fixed (no LAN address, no launch crash, signing hook), `releaseCheck` | 503 for outages, idempotency lease, corrected restore | — | Implemented where possible locally; **device-verified** release-shrunk build incl. a video call (found and fixed a crash on every call); drills and restore drill run and passing; load 0 failures, no regression; deployment, signing key, Play listing, pentest **blocked on owner**; localization not started |

## 7. External dependencies (owner actions)

1. Add the new debug SHA-1 (above) to the Maps API key's Android restriction.
2. An HTTPS host for the WebAuthn relying party and `/.well-known/assetlinks.json`, plus a release keystore.
3. An SMS provider account for emergency contacts who do not use Cirava (none configured; the test provider never reports *delivered*).
4. Firebase project values for real FCM push (`CIRAVA_FIREBASE_*` in `local.properties`; service account on the server).
5. Brevo key for real email (local development uses the in-memory sink).
6. AI provider (Phase 19), media provider/TURN (Phase 20), Play Console + billing sandbox (Phase 23), production GCP project (Phase 22).

## 8. Order of work from here

Done in this recovery: Docker restored and `:backend:test` green; R1–R8, R10, R12, R13 fixed.

1. **Installed on the Xiaomi (2026-10-29 14:45).** `adb install` and `adb push` both fail on this
   phone in a way that looks like success: `push` reports 40–77 MB/s and "1 file pushed", and the file
   does not exist afterwards; `install` streams over the same sync channel and hangs. The shell channel
   is intact (a 30 MB file arrived with a matching md5). What works is a staged session over the shell:

   ```bash
   S=$(stat -c %s app-debug.apk)
   adb shell pm install-create -t -S $S                       # -> session id
   adb exec-in "pm install-write -S $S <id> base.apk -" < app-debug.apk
   adb shell pm install-commit <id>                           # -> Success
   ```

   Verified by `pm list packages`, `dumpsys package` (first install 14:45:25) and a cold launch with
   no `FATAL EXCEPTION`. Next on the device: sign-in against the LAN backend and the Phase 18 screens.
2. R9 — reach account-only emergency contacts (wake them and let them read the one alert they were
   named for), so no contact sits at `AwaitingRemoteCapability` for want of an SMS number.
3. ~~Trip watching~~ **Implemented** (2026-10-29): on a running, *shared* trip the trip card offers "Tell <circle> if I don't arrive" (a Journey check-in watching `SafetyWatch.Trip`, deadline ETA + 30 min via `TripWatchPolicy`); arrival completes it, cancelling the trip or unsharing it cancels it so no false "missed" alarm follows. Unit-tested (policy). **Not device-verified**: picking a destination needs the Maps key to accept the new debug SHA-1 (owner action), and arrival needs a real journey.
4. ~~18-D route deviation~~ **Implemented** (2026-10-29, ADR 0047): measured on the phone against the route as it was when the watch began (reroutes do not move it); 500 m for 5 min with fixes at least 100 m accurate, back within 300 m; raises one `RouteDeviation(session)` alert per journey at Important, told to the subject (who can resolve it) and the circle; contacts as for a miss. New cause end to end with one shared wire mapping (`SafetyCauseWire`) — the old per-site `else -> HelpRequested` would have shown a deviation, or any unknown cause, as a request for help. V020 replaces the cause CHECKs and makes "one alert per session" per cause. Tests: shared policy 5, backend 2, app 2. **Not device-verified** (needs a planned trip — Maps key — and leaving its route for 5 minutes). **18-E implemented** (2026-10-29, ADR 0048): one action, `StartCheckIn(duration, arriveAtPlaceId?)`, circle-scoped and only about the rule's author; authorized at execution against the safety resource; never stacks on a running check-in; idempotent per execution. Rules never raise or resolve alerts (deliberate narrowing, recorded in the roadmap). Verified: backend 2 tests + `infra/local/checkin-automation-validation.mjs` 7/7 on the live backend. The builder chip is not visually verified on the device.
5. Device suite + offline gate + privacy audits on the final Phase 18 tree.
6. ~~R11~~ **Done 2026-10-30** (ADR 0053): optional display names — a profile/name decision before Phase 19 (an assistant cannot name people who have no names).
7. Phases 19–23 in roadmap order, each with its ADR before code.

## 9. Post-Phase-23 gap closure (2026-10-30)

Starting point `2a64bcc`. Nothing from Phases 1–23 was rebuilt; the uninstalled `com.cirava.app.releasecheck`
was an intentional removal, rebuilt only for release verification.

### Residual matrix

| Class | Item | State |
|---|---|---|
| Product functionality | Consistent person names (R11) | **Done** — ADR 0053: optional display names, visible to active circle-mates only; the Your location screen, circle members, sharing lists, emergency-contact pickers, gathering attendees and calls now name people; the assistant labels people without ids |
| Product functionality | Gathering attendees listed an RSVP without saying who | **Fixed** |
| Reliability defect | Duplicate circle on a retry after a crash between commit and recorded outcome | **Fixed** — circle id derived from (creator, idempotency key); `CircleCreateCrashWindowTest` reproduces the window and was shown to fail without the fix |
| Reliability defect | Release build crashed on every launch once the map became home (R8 moved a Navigation SDK class out of its package) | **Fixed** — keep rule; verified on the phone in the shrunk build (docs/ops/drills.md) |
| Reliability defect | Notification tap at app start crashed navigation (graph not yet set) | **Fixed** in Phase 23's commit; covered by `NotificationFlowTest` |
| Privacy/security | Emergency-contact phone numbers and emails in logs or side tables | **Clean** — `infra/local/privacy-audit-contacts.sh` after `contact-sentinel.mjs`: 0 hits in the backend log, 14,469 lines of device logcat, outbox, alerts and deliveries, audit rows and Redis; the sentinels proven present in the contacts table and drawn on the phone |
| Privacy/security | Known vulnerabilities in shipped dependencies | **Found 36, fixed** — `infra/local/osv-scan.mjs` (OSV database): jackson 2.18.2/3.2.1, netty DNS 4.2.13, httpclient5 5.3.1/httpcore5 5.2.4, OpenTelemetry 1.66, Guava 33.3.0, protobuf-javalite 3.22.3. Patched versions pinned as constraints; rescan: 0 of 411 coordinates |
| Backend integration | SMS provider | **Implemented** — `TwilioSmsProvider`, config-validated, tested against a mock Twilio; not live (no account) |
| UX/accessibility | Touch targets under 48 dp on the map and Circles | **Fixed** (docs/a11y/accessibility-review.md) |
| UX/accessibility | Large text | **Checked** — `LargeTextTest` at 200 % |
| UX/accessibility | TalkBack walkthrough, reduced motion, display size | **Not verified** — needs a person and system settings on the owner's phone |
| UX/accessibility | Localization | **Not complete** — shell and You hub moved to resources; 1,258 literals measured; plan in docs/l10n/localization-plan.md; Urdu not shipped without a reviewed translation |
| Hardware validation | Passkeys with a real HTTPS RP; Maps/Places with release signing; real route deviation; trip-watch arrival; background sharing while moving; FCM on a locked phone; two-phone calls; calls across networks | **Not verified** — each needs real infrastructure or a real journey/second phone; listed in docs/ops/external-integrations.md |
| External dependency | Hosting, signing, Firebase, SMS, TURN, Anthropic, Maps restrictions, Play Billing, email | **Owner** — checklist with exact settings in docs/ops/external-integrations.md |
| Legal/store | Privacy policy entity and URL, deletion web link, content rating, penetration test | **Owner** — docs/store/play-readiness.md |

### Safety and AI boundaries (re-checked, unchanged)

Automations may start the owner's check-in and never raise or resolve an alert (ADR 0048); a person
confirms they are okay themselves. The assistant reads only through Cirava's services as the asker,
proposes tasks that need the person's confirmation, and now names people by labels and display names
the asker may see — never by id. Membership gates neither safety nor any of these rules.

## 10. Final product completion wave (2026-10-31)

Starting point `8ec45fe`, installed on the phone: `com.cirava.app` (debug), `com.cirava.app.releasecheck`
(shrunk release check, reinstalled 2026-10-30 at the owner's approval), `com.cirava.app.test`. Test
accounts and their data were kept; the only test data changed was the audit's own (a check-in and a
help request the contact-sentinel exercise opened were cancelled and confirmed okay afterwards).

### What was found and done

| Class | Item | State |
|---|---|---|
| Product defect | Shopping items could not be removed | **Fixed** — `DELETE /v1/…/shopping-items/{id}` (idempotent, `ManageShoppingList`), app remove button with a spoken label, offline outbox (`RemoveShoppingItem`); `PlannerFlowTest`, `StoredOutboxCodecTest`. On the phone: an item added and removed stayed gone after an app restart, and the database held 0 test items |
| Product defect | Messaging on a phone that starts empty (fresh install, second app, sign-in again) showed no history, dropped own messages from elsewhere, and never resent a send that failed offline | **Fixed** — ADR 0045 findings. Cross-app test on the phone: send, server persisted, history in the other app, reply back, both apps restarted, offline send resent once the server returned: **all pass** |
| Wrong claim corrected | "Messages stay on this device until messaging sync is available" was shown on every build | **Fixed** — reflects whether a server is bound |
| Privacy | Your location → cloud sharing listed raw account ids | **Fixed** — names through `PersonNames` |
| UX | Recent check-ins dated a cancelled one by when it would have ended | **Fixed** — dated when it ended; a missed one keeps its deadline (`SafetyCopyTest`) |
| Localization | 1,258 user-facing literals in Kotlin | **Not complete** — 600 strings moved to resources; **756 literals remain** (Copy objects, interpolated text, semantics labels). Guards: `HardcodedStringGuardTest`, `extract-strings.mjs --check`. Urdu: review sheet only, 29 unreviewed drafts, no `values-ur` (docs/l10n/localization-plan.md) |
| Accessibility | Automated audit on Map (sheet collapsed and expanded), Safety, Messages, a conversation, Shopping, Emergency contacts, You, Privacy | **No defects.** Two short-target readings were rows clipped by the bottom bar (full size when scrolled into view). TalkBack walkthrough for the owner: docs/a11y/talkback-walkthrough.md — **not yet walked by a person** |
| Reliability | Circle-create crash window | **Re-verified** — `CircleCreateCrashWindowTest` 2/2 in the fresh backend run |
| Privacy | Emergency-contact sentinels | **Clean, re-run** — 0 hits in backend log, device logcat, outbox, alerts, audit rows, Redis; sentinels proven present in the table and on screen |
| Security | Shipped dependencies | **Clean, re-run** — OSV: 0 known vulnerabilities in 413 coordinates |
| Release | R8 keep rule for the Navigation SDK | **Re-verified** — new `releaseCheck` build opens the map, syncs messages, shows shopping removal; no crash in the crash buffer |

### Fresh runs on the final tree

| Suite | Result |
|---|---|
| `:shared:test` | 443 / 443 |
| `:backend:test` | 396 / 396 |
| `:app:testDebugUnitTest` | 486 / 486 |
| `:app:lintDebug` | 0 issues, no baseline |
| `:app:assembleReleaseCheck` (R8) | built, installed, checksum-matched, run on the phone |
| Instrumented suite on the phone | 178 run, 0 failures (169 executed, 9 staged/manual-gate tests skipped by assumption, as in every run). Two interruptions before this, both environmental and recorded: a map test that waits up to 90 s for a real fix failed when the screen slept (the test now keeps the screen on), and the phone's Developer options, open behind the tests with a debug app selected, force-stopped Cirava when it resumed |

Cirava is **not production-ready**: every item in docs/ops/external-integrations.md is still the
owner's to set up, the hardware scenarios in §9 remain unverified, localization is incomplete, and no
person has walked the app with TalkBack.

## 11. Every-screen walkthrough (2026-10-31, later)

Every tab and every You page was opened on the phone and each feature exercised; the code was searched
for unfinished markers (none) and for user-visible "not yet" claims, each checked against this build.

| Found | Severity | Now |
|---|---|---|
| A check-in cancelled, or "I'm okay" given, while the server was unreachable said it was done; the resend ran only on the next foreground, sign-out erased it, and the server later told the circle the person had **missed** the check-in | Safety | **Fixed** — unsent acts are remembered, retried with backoff while the app is open and at once when the network returns, flushed before sign-out; the confirmation says the circle may not know yet; the send happens after the lock, so the screen never freezes. On the phone: a cancel made with the server down reached it 52 s after it returned, untouched |
| Driving mode "shared" with a circle reached no other phone (the grant lived only on the device) | Feature missing | **Built** — `driving_presence` (V025), `PUT /v1/driving/presence`, `GET /v1/circles/{id}/driving` for active members only; circle detail shows who is driving; in the data export and inventory |
| Circle rename existed on the server but had no button | Feature unreachable | **Fixed**; renamed on the phone, confirmed in the database, renamed back |
| Planner screens had no title, back arrow or circle picker — always the first circle | Feature unreachable | **Fixed** (`PlannerFrame`) |
| Birthdays and announcements could not be removed ("Until removed" with no remove) | Feature missing | **Built** — server routes (birthdays: any member; announcements: author or owner/admin); removal checked on the phone and in the database |
| Gathering invites always empty; member birthdays read "Someone in your circle" | Feature incomplete | **Fixed** — names through `PersonNames` |
| Circle detail said sharing arrives "not yet"; temporary-sharing expiry printed a raw timestamp | Wrong text | **Fixed** |
| An in-app "confirm you're okay" banner stayed up after the alert was resolved | UX | **Fixed** (`NotificationServiceTest`) |

Unchanged and honest, because they need the owner's accounts: live notifications while the app is
closed (Firebase), place search and release-signed maps (Maps keys), the assistant (Anthropic key),
texts to contacts who don't use Cirava (Twilio), passkeys (HTTPS domain), paid plans (Play Console).
Without Firebase, other phones see a driving change or a planner change when they next open the screen.

### Fresh runs after the walkthrough fixes

| Suite | Result |
|---|---|
| `:shared:test` | 443 / 443 |
| `:backend:test` | 401 / 401 (includes `DrivingPresenceFlowTest` 3, planner removals 2) |
| `:app:testDebugUnitTest` | 491 / 491 |
| `:app:lintDebug` | 0 issues, no baseline |
| `:app:assembleReleaseCheck` (R8) | built, installed (checksum matched) and run on the phone: map, circle detail with Rename, and driving sharing end to end — shared and driving, ended, made private — each confirmed in the database; no crash |
| Instrumented suite on the phone | Two full runs, each **177 / 178**: one different test failed each time (`DrivingFlowTest.aCorruptStore…`, then `MessagingFlowTest.messageActions…`), both with "no compose hierarchies" — the app was not in front. Each passed every isolated re-run (driving 3/3, 6/6 tests each). The phone's log had rotated past both moments, so the cause is **not established**; the phone was in use during the runs. Not counted as a pass. A third full run with the phone left alone: **OK (178 tests), 0 failures** (169 executed, the same 9 staged tests skipped by assumption). |

## 12. Release readiness gate (2026-10-31)

The full gate report, with every feature's evidence level and the verdict, is
[docs/ops/release-readiness.md](../ops/release-readiness.md). **Verdict: Not Ready** — no hosted
backend or HTTPS domain (the release build has no server address), no Firebase, no feature verified
across two phones or two networks, Urdu unreviewed, no human TalkBack walkthrough, no legal review
or penetration test. Final runs on `8802b22`: shared 443/443, backend 401/401, app 493/493, lint 0,
instrumented OK (179) with 9 skipped by assumption, release APK audit clean, OSV 0 of 413.
