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
| 25 | HawkScan | Not run: no `HAWK_API_KEY` |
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
| E3 | Change the signing password | PowerShell on this PC, below | One script does all of it: checks the certificate and that it can sign, then changes the keystore, its backup and the settings, or nothing | 0 | Delete `*.previous` after the next release build works |
| E4 | Decide about Google billing **before 24 December 2026** | [console.cloud.google.com/billing](https://console.cloud.google.com/billing) → My Billing Account | Read there 24 Nov: free trial, **ends 24 December 2026**, $300 of $300 left, $0 spent. **If nothing is done the map and place search stop that day and nothing is charged.** *Upgrade* keeps them: use inside the free monthly amounts stays free, above them the card is charged | 0 to look; 0 within the free amounts | Say if and when you upgrade; E5 the same hour |
| E5 | Cap the daily use, straight after upgrading | [Quotas](https://console.cloud.google.com/iam-admin/quotas?project=cirava-509311&service=places.googleapis.com) | **Cannot be done first**: read 24 Nov, all 30 Places limits say *Adjustable: No* on a free trial (175,000 autocompletes a day). The figures, under the free amounts, are in `free-setup-guide.md`. **A budget alert only emails; a quota stops.** I can set them once you have upgraded | 0 | — |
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

## G. Release candidate

| | |
|---|---|
| Version | 1.0, versionCode **4**, `com.cirava.app`, release variant (R8 on). Installed on the Xiaomi over v3, 24 Nov 19:04, on the owner's yes: data and sign-in kept, cold start 1.5 s, no crash |
| Commit | `32d7598`; only documents follow it |
| AAB | `D:CiravaBackupselease-v4-32d7598cirava-1.0-4.aab`, 62,647,561 bytes, SHA-256 `cb6bb34c87ae0698c8cd2aae570b80636da929e02e4a4d67492a945b0952aaaf` |
| APK (same build) | `cirava-1.0-4.apk`, SHA-256 `2e0027f8c8bbae0d2a74c9e5e2555582ef014df9ab13a2f3a74371cbd2d531c3`; this is the file installed |
| Mapping | `mapping.txt.gz` beside it, SHA-256 `7df78ea1…f7f34`; also inside the AAB |
| Signed with | The upload key, SHA-256 `86:AB:C2:57:…:D2:79`; keystore and its backup have equal checksums |
| Built with | AGP 9.4.0, Gradle 9.6.0, Kotlin 2.2.10, JDK 25 |
| Audits | `release-manifest-audit.mjs` 18/18, `release-apk-audit.mjs` 10 pass, 0 fail (line for line what v3 gives). Four Google keys are in the app: Cirava's Maps key (manifest) and Firebase key, and one constant each inside Google's Navigation and Places libraries |
| Backend, schema | Built from `e004dea` (no source change since the tested 748c64f), live since 24 Nov 14:04 UTC on the owner's yes; jar checksum read back; backup taken and copied off first; rollback `prebuilt/app.prev-9964f5f`; V025, no migration. First minutes with v4: every answer 200, realtime connected, nothing 500 |
| Not established | Byte-for-byte reproducibility: the same commit was not built twice |

Tests, 24 November 2026, read from the JUnit files:

| Suite | Passed | Failed | Skipped | When |
|---|---|---|---|---|
| App unit (`:app:testDebugUnitTest`) | 549 | 0 | 0 | 748c64f |
| Shared (`:shared:test`) | 445 | 0 | 0 | 748c64f |
| Backend (`:backend:test`, PostgreSQL and Redis) | 424 | 0 | 0 | 748c64f. Two runs before it stopped because the PC ran out of memory and the containers with it |
| Backup script (`test-backup.sh`) | 15 | 0 | 0 | On the server |
| Release lint | 0 errors, 7 warnings | | | 32d7598 |
| Text audit | 0 outside the allow-list | | | |
| Dependencies (OSV) | 413 packages, 0 known | | | 2d9742a; no dependency has changed since |
| **Instrumented, on the phone** | **Not run** | | | It installs a debug-signed `com.cirava.app`, which cannot replace the release without uninstalling it and losing the owner's data on the phone. Needs another phone, or a test build under its own name |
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
