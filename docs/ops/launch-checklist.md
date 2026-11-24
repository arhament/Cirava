# Launch checklist (2026-11-24)

The one list. **Done** means seen to work, with the evidence named; **Built** means written and tested by machine
only; **Owner** needs a person, an account or a decision. Nothing here is marked done for the owner.

**Verdict: release candidate for closed testing. Not ready for production.** What stands between: the two-phone tests
(nothing has been tried between two people), notifications seen on a closed phone, Google's 12-tester / 14-day test,
and a legal reading of the privacy policy.

## A. Product

| # | Item | State | Evidence |
|---|---|---|---|
| 1 | Accounts, email codes, passkeys | Done on one phone | Sign-in on the release, 22-23 Nov |
| 2 | Circles, invitations, roles | Built; invite link on one phone | Two-phone plan A |
| 3 | Location sharing | Built; live position on one phone | Plan B |
| 4 | Messages | Built; one phone | Plan C |
| 5 | Planner: gatherings (now editable), tasks (now assignable), lists (now renamed and deleted), birthdays, announcements | Built; new screens **not yet seen on a phone** | Plan D |
| 6 | Check-ins, help, emergency contacts | Built; check-in on one phone | Plan E |
| 7 | Automations: any time; reminders now reach people | Built; new | Plan F |
| 8 | Calls | Built; relay measured on the server only | Plan G |
| 9 | Notifications with the app closed | **Two defects fixed today**; accepted by Google; never seen on a phone | Plan H |
| 10 | No false "saved" | Fixed in planner and automations; "will sync" only where something is queued; refused later is said | Unit tests |

## B. Servers

| # | Item | State | Evidence |
|---|---|---|---|
| 11 | Production on Oracle Always Free + Tailscale Funnel, free | Done | Health ok through the public name; survived a reboot on 22 Nov |
| 12 | Backups validated, retried, private, copied off | Done | `test-backup.sh` 15/15; new dump uploaded |
| 13 | Restore from the real bucket | Done | `docs/ops/drills.md`: 52 tables, 95 rows, 93 foreign keys, sign-in |
| 14 | Monitoring and alerts | Done | 35 checks + 6 from outside, every 5 min; both test emails accepted by Brevo. **Owner: confirm they arrived (check spam)** |
| 15 | Logs rotate; backend holds no schema password; rpcbind off; secrets folder closed | Done | Read back on the server |
| 16 | TURN: private ranges refused, quotas, no TCP relay | Done | Relay to relay 80/80 on UDP and TCP; metadata and tailnet refused. The relay's own address stays reachable over UDP, which relayed calls need; only Tailscale listens there |
| 17 | Backups deleted after 30 days | **Owner decision** | `infra/oracle/backup-retention.mjs --apply`; then deploy the privacy pages that say so |
| 18 | Backend of this candidate live | Done | 24 Nov 08:31 UTC, no migration, rollback `prebuilt/app.prev-dad406b` |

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
| E1 | Confirm two emails "[Cirava] Test alert" (one from `cirava`, one from `cirava-micro`) | Your inbox, spam | If not there, say so: alerts do not work until they do | 0 | Monitoring is on |
| E2 | Decide: delete off-machine backups after 30 days | Reply yes or no | Grants Oracle's own storage service permission on that one bucket | 0 | I run it and publish the two pages |
| E3 | Change the signing password | PowerShell on this PC, below | The key itself does not change | 0 | Put the new password in `local.properties`; copy the keystore to the backup folder again |
| E4 | Check Google billing | [console.cloud.google.com/billing](https://console.cloud.google.com/billing) → your account → Overview | Read: *Free trial credits expire on …*. Believed about 23 December 2026. **If nothing is done the map and place search stop then.** The button is *Activate full account*: it starts billing above the free monthly amounts. Do E5 first | 0 to look | Tell me the date |
| E5 | Cap the map's daily use first | [Quotas](https://console.cloud.google.com/google/maps-apis/quotas) | Set *requests per day* for Maps SDK, Places (New) and Navigation SDK to small numbers (for example 300, 100, 30). **A budget alert only emails you; it does not stop spending.** A quota does | 0 | Then E4 if you accept it |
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

E3, privately (it asks for the old password, then the new one twice; nothing is shown):

```powershell
keytool -storepasswd -keystore D:\CiravaSecrets\cirava-upload.jks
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
| Version | 1.0, versionCode **2**, `com.cirava.app`, release variant (R8 on) |
| Commit | `fbfab6e`; the app's code is the same as in that commit, only documents follow it |
| AAB | `D:\CiravaBackups\release-v2-fbfab6e\cirava-1.0-2.aab`, 62,628,561 bytes, SHA-256 `732520dfd0c8cd9e057a30a1599e9f2149e63106b4a62076b40c4ed1f9e27423` |
| APK (same commit) | `cirava-1.0-2.apk`, SHA-256 `f6e0ab01696d77939a38d1e6b861d730126018c15535e26dfbc8d96278752b9a` |
| Mapping | `mapping.txt.gz` beside it, SHA-256 `78e0e79b…cea4cc4`; also inside the AAB |
| Signed with | The upload key, SHA-256 `86:AB:C2:57:…:D2:79`; keystore and its backup have equal checksums |
| Built with | AGP 9.4.0, Gradle 9.6.0, Kotlin 2.2.10, JDK 25 |
| Audits | `release-manifest-audit.mjs` 18/18, `release-apk-audit.mjs` all pass. Four Google keys are in the app: Cirava's Maps key (manifest) and Firebase key, and one constant each inside Google's Navigation and Places libraries |
| Backend, schema | Built from 5c587e2 (same backend and shared code), live since 24 Nov 08:31 UTC; V025, 25 of 25 |
| Not established | Byte-for-byte reproducibility: the same commit was not built twice |

Tests, 24 November 2026, read from the JUnit files:

| Suite | Passed | Failed | Skipped | When |
|---|---|---|---|---|
| App unit (`:app:testDebugUnitTest`) | 541 | 0 | 0 | 5c587e2 at 13:44; Gradle found the inputs unchanged at fbfab6e, which changed only the manifest and a script |
| Shared (`:shared:test`) | 444 | 0 | 0 | Sources unchanged since the run at 97d14ad |
| Backend (`:backend:test`, PostgreSQL and Redis) | 413 | 0 | 0 | Sources unchanged since the run at 97d14ad. An earlier run had one failure: the PC slept four hours in the middle of it |
| Backup script (`test-backup.sh`) | 15 | 0 | 0 | On the server |
| Release lint | 0 errors, 7 warnings | | | fbfab6e. The first run found 4 errors, all from 23 November; fixed |
| Text audit | 0 outside the allow-list | | | |
| Dependencies (OSV) | 413 packages, 0 known | | | |
| **Instrumented, on the phone** | **Not run** | | | Compiles. No phone was connected. Last run 31 October, before most of this |
| **HawkScan, penetration test** | **Not run** | | | No key; no tester |
