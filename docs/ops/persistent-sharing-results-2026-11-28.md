# Persistent location sharing (ADR 0054): test results, 28 November 2026

Source: `053759f` (join-link fix), `951ba27` (persistent sharing), `7b0064c` (publish sequence fix), `a371d59` (three fixes from
the phones), on the branch
`claude/cool-kilby-ba0feb`; **not merged, not deployed, no final AAB**. Phones: the owner's Xiaomi (viewer only: its
account's sharing choice and its Family circle were not touched, and its app was not updated) and the Infinix X6885
with a second real account (the sharer), in the **Test** circle only. No SOS or emergency notification was sent.

## Automated

| Suite | Result | Notes |
|---|---|---|
| New unit tests | 25 | Decision per account and its migration (7), the publishing loop's transitions (11 + 2 for the sequence), status lines and header chip (3), plus the three older loop tests rewritten to the new model |
| Breakage check | caught | With the background-permission check removed, and with the loop no longer noticing a service started from the notification, the intended two tests failed; source restored |
| App unit | 580 / 580 (`a371d59`) | 557 before this work |
| Shared | 445 / 445 | |
| Backend | 427 / 427 (`951ba27`; no backend change since) | |
| Release lint | no issues (`a371d59`) | |
| Release audit of the test APK | passed | 26 permissions as expected (background location now in), 4 exported components (the new receiver is not exported), production server only, no secrets, upload key |

## On the phones

| # | Scenario | Result | Evidence |
|---|---|---|---|
| P0 | Update on a phone whose old switch was off | **Pass** | Infinix after `install -r`: "Sharing paused", no service, no notification. Nobody was switched on by the update |
| P1 | Opt-in shows the disclosure before any system prompt | **Pass** | "Share even when Cirava is closed?", Play's wording, Agree / Cancel (screenshot kept locally) |
| P2 | Background permission flow (Android 16) | **Pass** | Cirava's card named Android's own label "Allow all the time"; the button opened Android's location page for Cirava (Android 11+ flow); after choosing it, the card went away |
| P3 | Share with one person, app open | **Pass** | Within 5 s: header chip "Sharing approximately, 1 person can see you" (it said "Not sharing" while sharing before this change), "Sharing live (also when the app is closed). Last sent 5s ago", one service, one notification |
| D1 | **Defect found**: phone said "Sharing live", server held nothing | **Fixed in `7b0064c`** | After the update the phone's publish sequence restarted at 1; the server's cursor for that device was 2, so it answered "accepted" and stored nothing (`LocationService.publish`, "a retry of something already taken"). Database: no latest point for the account although the phone showed live. After the fix: stored, sequence above the old cursor |
| R1 | Recovery after an app update, app not opened | **Fail: phone's policy** | Android's broadcast history: the update broadcast to Cirava's receiver was **delivered** at 11:52 (first update) and **SKIPPED** ("assuming delivered") at 12:13. Cirava was never started, so no service and no tap-to-resume notification. Opening Cirava resumed sharing within 2 s (R2) |
| T1 | App closed, screen off (on AC power) | **Fail: phone's policy** | XOS `Usf_Hiber` froze Cirava 3 s after the screen went off, **with its location service and notification running** (and proxied its alarms and sensors). The server received no point for 14 minutes, where Cirava sends at least every 10 |
| — | Your Xiaomi as viewer | Works, with a lag | The new point appeared after a fresh snapshot (reopening Cirava); a live frame sent while the Xiaomi's screen was off is not replayed until the next snapshot or the next point |
| — | Only authorised people | **Pass** | Server audit: every share event for the Infinix account is in the Test circle (2 members); none in Family |
| T2 | Process killed while sharing | **Pass (one route)** | `am crash` cannot kill a release build, but Android itself killed Cirava when its permission changed (T5a) and restarted the sticky service 1 s later: without "Allow all the time" it did not enter the foreground and posted *Location sharing is paused — tap to resume* (as designed). With the permission held, the restart route is unit-tested only |
| T3 | Pause, then a restart | **Pass** | Switch off: "Sharing paused", service and notification gone, the server's stored point deleted (0 rows), the Xiaomi showed "Stopped sharing" with no marker. Reinstall (restart): Android **delivered** the update broadcast this time and Cirava started nothing; after opening, still paused; no point sent |
| T4 | Resume | **Pass, with a viewer defect (fixed)** | Switch on: "Sharing live while the app is open" within 6 s; "keep sharing when closed" on again through the disclosure, service running. **Defect:** the open Xiaomi kept "Stopped sharing" (the pause had marked the member ended and later live points were dropped); reopening Cirava showed her at once. Fixed in `a371d59` (a held-back point makes the viewer ask the server); **unit-tested only**, because the Xiaomi's app was not updated. (A mis-tap of mine turned "keep sharing when closed" off before this; it was turned back on through the disclosure) |
| T5a | Settings: "Allow only while using the app" | **Pass** | Android killed Cirava; the sticky service came back and offered *tap to resume* (see T2) |
| T5b | Tap *tap to resume* | **Pass, then frozen** | The service started from the notification without opening the app and sent a point; 3 s later XOS froze Cirava (not on screen) |
| T5c | Settings: "Don't allow" | **Pass, with two UI defects (fixed)** | Android killed Cirava ("permissions revoked"); no service, no notification; the status said "Location access is off, so nothing can be sent" and the decision stayed on. **Defects:** the header chip still said "Sharing approximately, 1 person can see you", and two permission prompts stacked. Fixed in `a371d59`; on the phone after the fix: chip "Not sharing", one prompt |
| T5d/e | Allow location again | **Defect found and fixed** | Before the fix: sharing resumed only "while the app is open" (its service had failed to start without permission and nothing retried), so leaving the app would have stopped it. After `a371d59`, on the phone: service running 2 s after allowing, "Sharing live (also when the app is closed)" |
| T6 | Reboot, "Allow all the time", Cirava not opened | **Pass, then frozen** | First reboot: someone opened Cirava, so it proved nothing (the boot broadcast reached Cirava only about 2 min after boot). Second reboot, only unlocked: XOS let Cirava run for the boot broadcast (13:10:02 local), the receiver **started the location service from the background** (Android: "Background started FGS: Allowed … uidState: RCVR", 13:10:07), and the server received a fresh point (08:09:54 UTC). 5 s later XOS froze Cirava again |
| End | The second person's phone left as found, nearly | — | Sharing paused, the permission to the owner revoked, no stored point, no service. Its Cirava location permission is still "Allow all the time" (it was "while using the app" this morning) |
| — | XOS battery exemption | **Not tried** | Adding Cirava to Android's battery-optimisation exemption on the Infinix was refused by this session's safety check; whether XOS honours it is unknown |

## What this means

- On Android as Google ships it, the design holds: opt-in kept per account, pause kept, the service restarts from the
  background only with "Allow all the time", and a tap-to-resume notification otherwise (unit-tested).
- On Infinix/XOS, as on HyperOS without Autostart, the manufacturer's power manager decides: it froze Cirava with its
  service running and skipped the update broadcast. **Persistent background sharing cannot be promised on these
  phones** until the person exempts Cirava in the phone's own settings. Testers must be told; the status a viewer sees
  stays honest (the age grows, never "live").
- Google Play: background location now needs the location-permissions declaration and video before release.
