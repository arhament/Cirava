# Persistent location sharing (ADR 0054): test results, 28 November 2026

Source: `053759f` (join-link fix), `951ba27` (persistent sharing), `7b0064c` (publish sequence fix), on the branch
`claude/cool-kilby-ba0feb`; **not merged, not deployed, no final AAB**. Phones: the owner's Xiaomi (viewer only: its
account's sharing choice and its Family circle were not touched, and its app was not updated) and the Infinix X6885
with a second real account (the sharer), in the **Test** circle only. No SOS or emergency notification was sent.

## Automated

| Suite | Result | Notes |
|---|---|---|
| New unit tests | 25 | Decision per account and its migration (7), the publishing loop's transitions (11 + 2 for the sequence), status lines and header chip (3), plus the three older loop tests rewritten to the new model |
| Breakage check | caught | With the background-permission check removed, and with the loop no longer noticing a service started from the notification, the intended two tests failed; source restored |
| App unit | 579 / 579 (`7b0064c`) | 557 before this work |
| Shared | 445 / 445 | |
| Backend | 427 / 427 (`951ba27`; no backend change since) | |
| Release lint | no issues (`7b0064c`) | |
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
| T2 | Process killed while sharing | **Not testable here** | `am crash` has no effect on a release build and a debug build would replace the app (and the second person's sign-in). Covered by unit tests only |
| T3–T6 | Pause and restart, resume, permission revoked, reboot | **Not run yet** | The Infinix locked itself (pattern lock): it needs its owner to unlock it. A reboot also needs an unlock before Android tells any app the phone has started |
| — | XOS battery exemption | **Not tried** | Adding Cirava to Android's battery-optimisation exemption on the Infinix was refused by this session's safety check; whether XOS honours it is unknown |

## What this means

- On Android as Google ships it, the design holds: opt-in kept per account, pause kept, the service restarts from the
  background only with "Allow all the time", and a tap-to-resume notification otherwise (unit-tested).
- On Infinix/XOS, as on HyperOS without Autostart, the manufacturer's power manager decides: it froze Cirava with its
  service running and skipped the update broadcast. **Persistent background sharing cannot be promised on these
  phones** until the person exempts Cirava in the phone's own settings. Testers must be told; the status a viewer sees
  stays honest (the age grows, never "live").
- Google Play: background location now needs the location-permissions declaration and video before release.
