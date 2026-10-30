# Accessibility review (2026-10-30)

What was checked, how, and what is still unverified. "On the phone" means the Xiaomi test device over
Wi-Fi adb, reading the same accessibility tree TalkBack reads (`uiautomator dump`).

## Checked

| Item | How | Result |
|---|---|---|
| Every control has a spoken label | `infra/local/a11y-audit.mjs` on Map, Circles, Safety, Messages, You, Membership, the name dialog | No unlabelled control |
| Touch targets ≥ 48 dp | same | **Found and fixed:** the map's Check in / Safety pills and save-spot button (42 dp), the people-sheet handle (34 dp), the Circles sync/retry line (43 dp). Pills and the handle are now at least 48 dp, with 16 dp clearance above the sheet. (The You list's last row reads short only where the bottom bar clips it while scrolling.) |
| Large text | `LargeTextTest` (instrumented): You, Circles, Membership at 200 % font scale, set inside the test | Every row reachable by scrolling and displayed |
| Headings | `ScreenHeader` marks screen titles as headings (`semantics { heading() }`), so TalkBack's heading navigation jumps between screens' titles | By construction; spot-checked in the tree |
| Spoken state | Tabs speak counts ("Messages, 3 unread") and attention ("Safety, needs attention"); the sheet handle speaks "Expanded"/"Collapsed"; freshness is text, never colour alone | In the tree |
| Map alternative | Everything on the canvas is also in the sheet as text: each person with freshness and status, hidden people with their reason, places, your own state | `MapScreenStateTest` |
| Contrast | `ThemeContrastTest`: every text/container pair of the shipped light and dark schemes ≥ 4.5:1; avatar tones ≥ 7:1 by construction | Passing |
| Banners | In-app banners now sit below the status bar; each has Open and Dismiss, and tests dismiss them like a person would | On the phone |

## Not yet verified (needs a person, or a system setting this review did not change)

- **A full TalkBack walkthrough** by a person: swipe order through the map sheet, dialogs (the name
  dialog, the help confirmation) and the call screen. TalkBack was not switched on, because it is a
  system setting on the owner's phone.
- **Focus order** inside the map overlays (switcher → Places → pills → sheet) was read from the tree,
  not heard.
- **Reduced motion**: the sheet animates with `animateDpAsState`; behaviour with "Remove animations"
  on was not observed.
- **Display size** (as opposed to font size) at its largest setting.
- **Dark mode on the phone**: covered by the contrast test, not looked at on the device.
