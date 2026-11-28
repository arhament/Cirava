# Launch checklist (2026-11-24)

The one list. **Done** means seen to work, with the evidence named; **Built** means written and tested by machine
only; **Owner** needs a person, an account or a decision. Nothing here is marked done for the owner.

**Verdict: release candidate for closed testing. Not ready for production.** What stands between: the two-phone tests
(a scripted second person has been tried, section I; two people on two phones have not), notifications seen on a closed phone, Google's 12-tester / 14-day test,
and a legal reading of the privacy policy.

## A. Product

| # | Item | State | Evidence |
|---|---|---|---|
| 1 | Accounts, email codes, passkeys | Done on one phone | Sign-in on the release, 22-23 Nov |
| 2 | Circles, invitations, roles | Built; invite link on one phone; joining and confirming seen from the owner's side (section I) | Two-phone plan A |
| 3 | Location sharing | Built; live position on one phone; seeing somebody else's, and losing it, section I | Plan B |
| 4 | Messages | Built; one phone; both directions with a scripted second person (section I) | Plan C |
| 5 | Planner: gatherings (now editable), tasks (now assignable), lists (now renamed and deleted), birthdays, announcements | Editing and lists done on one phone (section H); assigning, answers and live changes seen with a scripted second person (section I) | Plan D |
| 6 | Check-ins, help, emergency contacts | Built; check-in on one phone; hearing somebody else's, section I | Plan E |
| 7 | Automations: any time; reminders now reach people | Done on one phone (section H) | Plan F |
| 8 | Calls | Built; relay measured on the server only | Plan G |
| 9 | Notifications with the app closed | **Seen on a phone for the first time**: in the background, and with the process dead (section H). Not yet: locked, long idle, other kinds, between people | Plan H |
| 10 | No false "saved" | Fixed in planner and automations; "will sync" only where something is queued; refused later is said | Unit tests |

## B. Servers

| # | Item | State | Evidence |
|---|---|---|---|
| 11 | Production on Oracle Always Free + Tailscale Funnel, free | Done | Health ok through the public name; survived a reboot on 22 Nov |
| 12 | Backups validated, retried, private, copied off | Done | `test-backup.sh` 15/15; new dump uploaded |
| 13 | Restore from the real bucket | Done | `docs/ops/drills.md`: 52 tables, 95 rows, 93 foreign keys, sign-in |
| 14 | Monitoring and alerts | Done | 35 checks + 6 from outside, every 5 min; both test emails arrived (owner, 24 Nov) |
| 15 | Logs rotate; backend holds no schema password; rpcbind off; secrets folder closed | Done | Read back on the server |
| 16 | TURN: private ranges refused, quotas, no TCP relay | Done | Relay to relay 80/80 on UDP and TCP; metadata and tailnet refused. The relay's own address stays reachable over UDP, which relayed calls need; only Tailscale listens there |
| 17a | A dissolved circle and everything in it deleted 30 days later | Done: live since 24 Nov 11:46 UTC. First deletion due 23 Dec 2026 10:24 UTC | Backend 417/0/0 with it; removing either guard makes the tests fail. `scripts/dissolved-circles-preview.sql` on production, 24 Nov: two circles (one from 22 Nov with a gathering, task, list, message and check-in; today's test circle with a gathering), nobody in either, nothing due. After deploying and two maintenance passes: every one of 52 tables unchanged, 0 errors. Expired ("for an occasion") circles are **not** covered |
| 17 | Off-machine backups deleted after 30 days | Done 24 Nov, on the owner's yes | Rule read back: delete `cirava-*` after 30 days; permission for Object Storage on that one bucket only; a new backup still made and uploaded after it. First deletion 22 Dec. The privacy and account-deletion pages that promise it are live |
| 17b | Older copies the rule does not reach | Done 24 Nov, on the owner's yes: the standby's stopped database and three dumps; this PC's old volume and 14 dump files (7 of them empty or cut short) | Each listed first and compared: the same one account as production, and the standby's one circle is in production. The newest bucket backup restored before anything went (111 rows, 52 tables, 93 foreign keys). No unnamed volume holds data. The standby has today's kit and backend, configuration valid, nothing running |
| 17c | An old production backend was starting on this PC with Docker Desktop, holding real push and email credentials and a 21 Nov copy of the data | Found and removed 24 Nov | Its log: six starts, no push, no email. Docker Desktop resumes what was running when it closed, whatever the restart setting |
| 18 | Backend of this candidate live | Done | 24 Nov 14:04 UTC, no migration, rollback `prebuilt/app.prev-9964f5f`; privacy page carries the new sentence about names |

## C. Security and privacy

| # | Item | State |
|---|---|---|
| 19 | Git history: no key, keystore, `.env`, service account, Google key | Done |
| 20 | Dependencies: 413 shipped packages, none with a known vulnerability (OSV; a control package is caught) | Done |
| 21 | Live server: no dev endpoint, 401 without a session, no CORS, 3 MB refused, TLS 1.3, TLS 1.0/1.1 refused | Done |
| 22 | Ids from another circle no longer return that object; assignees must be members | Done, tested |
| 23 | `ACCESS_BACKGROUND_LOCATION` and storage removed from the release (the Navigation SDK added them) | Done |
| 24 | Signing passwords and two Google keys were printed into a private session on 23 Nov | **Owner**: section E |
| 25 | HawkScan | Not run: no `HAWK_API_KEY` (needs a StackHawk account: owner's decision) |
| 26 | Penetration test, certification | Not done, not claimed |
| 27 | Accessibility: automated checks | Done in October; **TalkBack walkthrough: owner** |
| 28 | Text: English only, all in resources except the backend's own messages and automation sentences | Accepted for the first release |

## D. Google Play

`docs/store/play-requirements-2026-11-24.md` (sources), `publish-checklist.md` (answers), `listing-draft.md`.
Precise-location declaration is new and **mandatory from 27 January 2027**.

## E. Owner actions, in order

Costs: **US$25 once** for the Play account. Everything else here is free. Nothing has been bought or turned on.

| # | Do | Where | Detail | Cost | Then |
|---|---|---|---|---|---|
| E3 | Change the signing password | PowerShell on this PC, below | **Done by the owner 28 Nov; checked read-only**: the new password opens the keystore and signs; certificate `86:AB:C2:57:…:D2:79` unchanged; the backup keystore is byte-identical; both settings files agree; `.previous` kept (opening it needs the old password); the password is in no Git object, log, transcript or build output | 0 | Delete `*.previous` when you are satisfied with version 6 |
| E4 | Google billing | — | **Done 27 Nov by the owner**: paid account; the $300 credit carried over until 24 December; $0 spent | 0 | — |
| E5 | Daily caps and a budget alert | — | Set 27 Nov; re-read and tightened 28 Nov on the owner's yes: place details 30 a day (its real SKU has 1,000 free a month), suggestions 300, Navigation 30, paid map loads 300, Street View 0, Routes and unused Places calls 0; billing account down to Cirava's one project; app key limited to its 3 APIs. Budget alert at US$1 before credits. App checked on the Xiaomi afterwards. Billed so far: $0. `free-setup-guide.md` | 0 | Routes key would not delete (harmless); SKU check scheduled 30 Nov |
| E6 | Replace the two Google keys | [Credentials](https://console.cloud.google.com/apis/credentials) | They are in every APK and restricted to the app, so this is tidiness, not an emergency. Keep the restrictions: package `com.cirava.app` and both SHA-1s | 0 | Put the new ones in `local.properties`; I rebuild |
| E7 | Plug in the Xiaomi | USB | So I can install the candidate and look at the new screens | 0 | I install and test what one phone can show |
| E8 | Second phone and a second person | `docs/ops/two-phone-test-plan.md` | About three hours | 0 | Results decide production |
| E9 | TalkBack walkthrough | `docs/a11y/talkback-walkthrough.md` | 30-40 minutes | 0 | I fix what you hear |
| E10 | Play developer account | [play.google.com/console/signup](https://play.google.com/console/signup) | Personal; legal name; government ID; a Visa or Mastercard, not prepaid; a phone you can verify with the Play Console app | **US$25 once, not refunded** | Create the app; publish-checklist sections 2-5 |
| E11 | Internal test | Play Console → Test and release → Internal testing | Upload the AAB, accept Play App Signing. Send me the *App signing key* SHA-1 and SHA-256 from App integrity | 0 | I add them to assetlinks, passkeys and key restrictions. Until then maps and passkeys fail on Play copies |
| E12 | Videos for declarations | Your phone | Continuous sharing (30 s); a call. Unlisted YouTube links | 0 | Paste into App content |
| E13 | Closed test: 12 people for 14 days without a break | Play Console → Closed testing | Anyone with an Android phone and a Google account; they must opt in and stay in | 0 | Apply for production; Google asks what they did and what changed |
| E14 | Someone who knows privacy law reads `/privacy` | — | Optional to publish, wise for an app about location | varies | I change what they say |
| E15 | Approve the production release | Reply, after I show the final details | Staged, 20% first | 0 | I do not submit without it |

E3, privately (it asks for the new password twice; nothing is shown):

```powershell
powershell -ExecutionPolicy Bypass -File D:\AndroidProjects\Cirava\infra\local\change-signing-password.ps1
```

Left off on purpose: Routes API (Cirava trips say they are unavailable and directions open in the maps app; it is billed
per route above a monthly free amount, so it stays off until you approve a figure), SMS (people without Cirava get no
text), the assistant, paid plans.

## F. Known limits to tell testers

- Notifications depend on the phone. HyperOS with Autostart off can hold them back or drop them.
- A safety act made offline and followed by a restart waits, on HyperOS, until Cirava is opened; the app says so.
- During quiet hours an ordinary notification is held in memory; if Android stops Cirava before they end, it is not
  shown, and the item is found in the app. Safety alerts are never held.
- Messages are not end-to-end encrypted. Call media is.
- Automations at a time run within about five minutes of it.
- On Infinix (XOS) phones, the phone's power manager freezes Cirava a few seconds after it leaves the screen, **even
  while continuous sharing's notification shows** (seen in its log, `docs/ops/infinix-instrumented-reruns.md`).
  Sharing and place arrivals then pause until Cirava is opened, unless the person allows Cirava to run in the
  background in that phone's settings. The person watching sees the position's age grow, never a false "live".

## G. Release candidate

| | |
|---|---|
| Version | 1.0, versionCode **6**, `com.cirava.app`, release variant (R8 on), target API 37. Built 28 Nov 13:22 PKT from master on the owner's yes. **Not installed on either phone** (they run 1.0 (5) and a test build); **not uploaded** |
| Commit | `4c23864` (master); git bundle `D:\CiravaBackups\cirava-rc-v6.bundle` |
| AAB | `D:\CiravaBackups\release-v6-4c23864\cirava-1.0-6.aab`, 62,670,180 bytes, SHA-256 `95392785ba276991b97e6953613782829d033c29531f6e9fe553d9376e6cc293` |
| APK (same build) | `cirava-1.0-6.apk`, SHA-256 `9af7a8cec6981702bd175af1feb7ecd4b443911226ec9691d2a24aad85127581` |
| Mapping | `mapping.txt.gz` beside it, SHA-256 `2ec2502d…cfc8a4`; also inside the AAB |
| Signed with | The upload key, SHA-256 `86:AB:C2:57:…:D2:79`, 4096-bit RSA, SHA384withRSA, with the password set on 28 Nov. AAB: `jar verified` (the same 1,822 "not signed in JarInputStream" notes as the accepted v5 AAB: how jarsigner reads bundles). APK: signature scheme v2 |
| Built with | AGP 9.4.0, Gradle 9.6.0, Kotlin 2.2.10, JDK 25 |
| Audits | `release-manifest-audit.mjs` all ok (26 permissions with background location, 4 exported components, production server, no secrets, upload key); `release-apk-audit.mjs` all pass (no developer, LAN, localhost or test address, no backend secret, no Cirava `http://`); Google keys by last 5 characters identical to v5: Maps `…88JTk` (Android-restricted, 3 APIs), Firebase `…U-5zw`, two Google library constants; the signing password is in none of the decompressed AAB or APK contents |
| Backend, schema | Live: `e004dea` since 24 Nov 14:04 UTC; V025. Version 6 needs no server change (no backend or contract change since; shared changes are used by the app only) |
| Reproducibility | **Established for the AAB**: two clean builds of `4c23864` gave the same AAB byte for byte and the same mapping. The two APKs have identical contents (1,814 entries, same CRCs) and differ only outside them |

Tests, 24 November 2026, read from the JUnit files:

| Suite | Passed | Failed | Skipped | When |
|---|---|---|---|---|
| App unit (`:app:testDebugUnitTest`) | 557 | 0 | 0 | 28 Nov, `c2e53f4` + versionCode 6 |
| Shared (`:shared:test`) | 445 | 0 | 0 | 28 Nov, `c2e53f4` |
| Backend (`:backend:test`, PostgreSQL and Redis) | 427 | 0 | 0 | 28 Nov, `c2e53f4` (no backend code changed since 11e842d) |
| Backup script (`test-backup.sh`) | 15 | 0 | 0 | On the server |
| Release lint | 0 errors, 0 warnings | | | 28 Nov, `c2e53f4` + versionCode 6 |
| Text audit | 0 outside the allow-list | | | |
| Dependencies (OSV) | 413 packages, 0 known | | | 2d9742a; no dependency has changed since |
| **Instrumented**, on the Infinix X6885 (Android 16), the owner's Xiaomi untouched | 170 | 1 | 9 opt-in measurements | 26 Nov, 11e842d + one test fix; two more did not finish. **Rerun one by one 28 Nov**: none of the three is an app defect, each was the phone freezing Cirava's process (section K) |
| **HawkScan, penetration test** | **Not run** | | | No key; no tester |

## H. On the Xiaomi, 24 November (HyperOS, release candidate, USB, charging, unlocked)

| Checked | Result |
|---|---|
| Update in place, v1 → v2 → v3 | Data and sign-in kept; background location and storage no longer declared; cold start 1.7 s; no crash |
| Push, Cirava in the background | Rule due 3:40 pm; server fired 3:41:38.8; Google accepted 3:41:39.0; phone received 3:41:39.2; shown **3:41:43.2**. Autostart denied |
| Push, process dead (`am kill`) | Fired 3:51:38.9; process started by it 3:51:39.2; shown **3:51:42.8**. Autostart denied |
| Lock-screen version | "Cirava", no circle, rule or place |
| Opening it | The Automations screen (its own intent, sent by adb) |
| Lists: make, second list, rename, delete, cancel, count in the question | Worked; server rows agreed |
| Task: add, remove. Assigning | Worked; not offered in a circle of one, as designed, so not seen |
| Gathering: make, edit name, day and time, call off | Worked: stored 27 Nov 9:00 pm, one hour, Asia/Karachi |
| A gathering stored in UTC by mistake | Reads 8:30 pm, no "times shown in Z" |
| Automation: any time, save, delete | Worked; closes only once saved |
| Continuous-sharing disclosure | Shown before turning on; Cancel leaves it off |
| Server during the session | 0 responses of 400 or more in the first hour, 0 of 500 or more after |

Found and fixed in v3, then seen fixed: the gathering title under the status bar, no back arrow, its time twice; a new list
not shown; "the 0 items"; 24-hour times in an automation's sentence. Wake-ups that name no circle no longer wait for a
circle refresh (unit-tested; not re-timed on the phone).

Not shown by this: a locked or long-idle phone, mobile data, Autostart on, any other kind of notification, anything between
two people. Location is switched off on the phone, so sharing was not tried. Left behind: two notifications in the tray, and
on the server the dissolved circle "Cirava test" with one called-off gathering.

## I. A scripted second person, 24 November

The owner's Xiaomi, the side-by-side test app (`com.cirava.app.releasecheck`), and a private server on the PC with its
own database; no push. The other person, "Sara", and a stranger were scripts calling the real API with their own
accounts. **This is not two phones or two people**: no second screen, no push, no mobile network, no calls, nobody
deciding anything. Production was not touched.

| Seen on the phone | Result |
|---|---|
| Sara joins by link; the owner confirms her | Worked; she is named while waiting (after the fix) |
| Messages both ways, a private conversation, unread counts | Worked |
| Task given to the phone; given to Sara; given back to anyone; the phone's own task ticked by Sara | Worked, live within 3 s (the last after the fix) |
| Gathering: invited, answered ("You · Going"), moved, venue removed, called off | Worked, live |
| Sara asks for help while Cirava is open | Red line within 4 s; "Sara in Two people asked for help"; "I've seen this" reached her; "Someone is okay" followed (after the fixes) |
| Sara misses a check-in, and asks for help from outside the circle; the phone is her emergency contact | Told, as her contact |
| Asked to be an emergency contact; agreed | Worked |
| Location: shared, aging, stopped | Pin and sheet agreed; the pin went at once and the sheet says "Not sharing with you" |
| Sara leaves | Told; nothing of hers left in the circle |
| The stranger, on seven routes | 403 or 404 on each |
| Crashes | 0 |

Found and fixed, with tests:

1. An open Cirava heard of a request for help, a check-in, or somebody joining only through a push. The server now also
   sends the wake-up over the open connection, to the same people (ADR 0039).
2. Whoever wrote a task, and whoever hosted a gathering, did not see the others' changes live.
3. A person just confirmed stayed a code ("Member b1db57") until Cirava was restarted; the owner was asked to confirm a
   code; an alert and a contact request did not say who. Names now, inside the app only (ADR 0053).
4. In-app lines showed the three oldest, so a request for help could be hidden, in the same colour. Urgent first, red.
5. A conversation's line stayed up after the conversation was opened.
6. An emergency contact outside the circle was never told the person is okay.
7. Attendees showed the reader as a code; now "You".
8. TalkBack's description of a map pin kept an old age. It no longer says one; the sheet does.

Known and left: somebody who is both in the circle and an emergency contact is told twice of one request for help.

Suites after the fixes: app 549, shared 445, backend 424; 0 failed, 0 skipped. One backend test failed once on the way: it
read four rows with the same time in an order nothing promised. Its steps now happen at their own times; what it
checks is unchanged.

## J. 26 November: checks before publication

| Asked | Done | Evidence |
|---|---|---|
| Retest the password script fully | Yes | `infra/local/change-signing-password.test.ps1` on throwaway PKCS12 keystores: six refusals each change no file (mismatch, short, forbidden character, same as before, different certificate, wrong old password); the good path changes keystore, backup and both settings files (also lines written with spaces), keeps `.previous`, prints no password, leaves nothing in TEMP, and works twice in a row; certificate fingerprint identical. The version before the last fix fails exactly one check, so the checks can fail. A full release build signed with the changed throwaway key verifies (APK Signature Scheme v2, `CN=Throwaway`, fingerprint as expected). The real keystore, its backup and both real settings files: unchanged by checksum |
| Seven lint warnings | Fixed | Five counts are now plurals (English said "1 characters"); text is read through `LocalResources`; `toUri`. Release lint: 0 issues |
| Duplicate contact notifications | Fixed | One tray place per alert; a contact's version after the circle's is dropped; the circle's after the contact's replaces it in the tray (no second sound) and in the app. Three unit tests |
| Host live updates and other two-person changes | Tested | Server: the owner calling off a member's gathering reaches the host live; an invite-only gathering reaches only those invited, a later invitee included, and the host hears an answer; a ticked shopping item reaches the list's maker; an owner's edit of somebody else's gathering is refused and tells nobody. App: the wake-up frame's wire format both ways, an unknown frame dropped, which kinds go live |
| Found by those tests | Fixed | The app offered an owner **Edit** on somebody else's gathering, which the server refuses ("only a host edits"). Now only *Call this off*; two on-phone tests |
| Push to a locked, idle phone | Done on the Xiaomi | Locked, screen off 18.6 min, forced deep Doze, on battery as far as Android knew, Cirava frozen by HyperOS: shown **4.7 s** after the server sent it. `docs/ops/xiaomi-notifications.md` |
| Two-phone acceptance | Ready | `two-phone-test-plan.md` (rows D12–D13, E9–E12 added) and `infra/local/two-phone-day.sh` (check, install release only, mark, server, shots, tray) |
| Instrumented suite | Run on the Infinix | 34 classes one at a time: **170 passed, 1 failed, 9 skipped** (measurements that need `-e benchmark`/`holdMinutes`/`offlineGate`, and one that needs a person to unlock). One failure was the test's own (it expected a 24-hour clock) and passes after the fix; the other is `theGeofenceEvaluatorProducesACrossingThatRunsARule`: the rule ran, a few seconds after the test's 30 s. Two did not finish in 5 minutes (`AndroidLocationDataSourceTest`'s real-fix test, `ContinuousSharingDeviceTest`). All three wait in the background, where the Infinix's own power manager ("Usf_Hiber") freezes the app's process, seen in its log. Exempting Cirava from it is a setting on that phone: not changed. The debug app and test app were uninstalled from the Infinix afterwards; it had no Cirava before |

Nothing was published, bought, upgraded or sent to anybody. Production was not changed today.

## K. 28 November: toward final release acceptance

| Asked | Done | Evidence |
|---|---|---|
| Place name from the suggestion | Yes, in the source; ships in versionCode 6 | The details request now asks Google only for id, location and address (Essentials tier, 10,000 free a month instead of 1,000); the name is the chosen suggestion's text. 557 app unit tests, 445 shared, release lint 0. The GetPlace cap stays at 30 a day until versionCode 6 is what people have; raising it is your call |
| Infinix: one failure, two timeouts | Rerun one at a time, with the phone's log | `docs/ops/infinix-instrumented-reruns.md`. Geofence test: **passed alone in 1.4 s**; run with its class it failed again, and the log shows XOS freezing Cirava 0.1 s into the test for 140 s, with nothing reaching the server meanwhile. Location-updates test: passed, but in 325 s for a 90 s cap: frozen 3 s in, for 317 s. Continuous sharing: passed in 592 s: XOS froze Cirava 5 s after its location foreground service started, for 583 s. **No app defect; a device limit with a product consequence** (section F). No phone setting was changed; no test was weakened |
| Release on the Infinix | Installed | The same release APK as on the Xiaomi (1.0, versionCode 5, SHA-256 `e1b99dc2…`), on the Infinix only, after its debug and test apps were removed. Starts in 0.5 s to the first onboarding page; not signed in (that is the second person's). The Xiaomi was only read |
| Two-person acceptance run | Prepared | `two-phone-test-plan.md`: phone B named, when it counts as passed, the areas asked for mapped to rows, XOS notes; `two-phone-day.sh install <apk> <serial>` and `clean <serial>`. **Not run**: it needs the second person and their own account |
| Commits and deployment | Consistent | Production runs the image built 24 Nov from `e004dea`; healthy (`/health/ready` 200, database and Redis ok), no errors in 24 hours. Since `e004dea` no backend or contract code changed; the shared changes (`CiravaEvent`, place search) are used by the app only. No redeploy needed |
| New signed AAB | **Waiting** | The signing password has not been changed yet (keystore and backup dated 1 Nov, no `.previous`). The AAB for versionCode 6 is built after you run the script and its result is checked |

Nothing was published, bought, upgraded or sent to anybody. Production was not changed. **The two-phone test has not
been done**: one phone was signed in throughout, the other has never been signed in.

## L. 28 November: persistent location sharing (ADR 0054)

| What | State | Evidence |
|---|---|---|
| Join link opens with an empty field | Fixed, `053759f` | On-phone test `JoinLinkArrivalTest` (compiled; to run with the next instrumented pass) |
| Persistent, opt-in sharing with recovery | Built, `951ba27` + `7b0064c`; **not merged** | `docs/adr/0054-persistent-location-sharing.md`; `docs/ops/persistent-sharing-results-2026-11-28.md`. App 579, shared 445, backend 427, release lint 0 |
| "Sharing live" while the server stored nothing after a restart | Fixed, `7b0064c` | Publish sequence kept across restarts; the phone claims sharing only when the server holds the point |
| **New Play blocker**: background location | Owner | Location permissions declaration + video in Play Console before release (draft in `docs/store/play-requirements-2026-11-24.md`); privacy page text updated in the repo, **not published** |
| XOS/HyperOS power managers | Known limit | Infinix froze Cirava with its service running and skipped the update broadcast; testers on these phones must exempt Cirava in the phone's own settings |
