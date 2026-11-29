# Map-first sharing: real-device verification, 29 Nov 2026

Base: master `394f593`. Fixes found on the phones: branch `fix/map-first-device-defects` (`5e46851`). Features asked
for on the day (battery, recent places, profile photos, addresses) and two more fixes: branch
`feature/people-details` (`a3c5b3c`, `c21cc02`, `4caa2b2`, built on the fix branch). **Nothing here is merged into
master.** The production backend **was** updated, on the owner's yes (section 5).

Classification: **PASS physically** (seen on a phone, against production), **PASS unit-only** (automated tests only),
**FAIL**, **BLOCKED** (could not be tried; why), **NOT TESTED** (deliberately not run; why).

Phones: Xiaomi 24117RN76G, HyperOS, Android 16 (the owner's primary phone, account "Arham"); Infinix X6885, XOS,
Android 16 (secondary; its account belongs to another real person, "Tehmina", whose profile, name, email, password and
settings were not changed; no Android setting was changed on either phone). Only the existing Test circle was used;
the Family circle and its grants were not touched. No coordinates, emails, tokens or full ids appear here; account and
circle ids are 6-character prefixes. Times are UTC unless marked local (UTC+5). The map and person screens set
FLAG_SECURE: they were read through the accessibility tree, never screenshotted; FLAG_SECURE was not bypassed.

## 1. Build and install

| Item | Result |
|---|---|
| Test APK from `394f593` (morning) | SHA-256 `95d6caf0…41ec`; release lint "No issues found"; APK and manifest audits pass; signed with the upload key (`86abc2573602…d279`, CN=Cirava); no password inside. Installed over the existing app on both phones with data kept (Infinix 01:56, Xiaomi 01:57, the Xiaomi on the owner's approval); both signed in, no crash, the owner's sharing state kept |
| Test APK from `c21cc02` (after the backend deploy) | SHA-256 `e3303e5f…2d8`; same audits pass; same certificate. Installed with data kept on the Infinix 02:57:22 and the Xiaomi 02:57:40; both signed in and sharing within a minute |
| Test APK from `4caa2b2` (the last fix) | SHA-256 `676baf6a…dab5`; release lint 0 issues; audits pass; same certificate. Installed with data kept on both phones 03:25 |
| Not done | No AAB built; nothing uploaded to Play; nothing published |

## 2. Results by area

| # | Area | Result | Evidence |
|---|---|---|---|
| 1 | App opens, stays signed in after update | **PASS physically** | Both installs above; no sign-in asked |
| 2 | First-time setup after create / join, "Not now" | **NOT TESTED** | Needs a new circle or a new join; the brief allows only the existing Test circle. The same set-up screen was reached from the map card on 28 Nov |
| 3 | Recipients: everyone / one / changing | **PASS physically** (one) · **BLOCKED** (several) | Only two accounts exist, so "everyone" and "one" are the same person and "multiple" cannot be shown |
| 4 | Durations: UI equals server | **PASS physically** | On the Xiaomi's person screen for Tehmina: 1 hour → server validity 01:00:00; 8 hours → 08:00:00; 24 hours → 1 day; Until I stop → no end. Each "Stop" revoked the previous grant (02:59–03:00) |
| 5 | Permission flows | **PASS physically on 28 Nov** (not re-run) | `docs/ops/persistent-sharing-results-2026-11-28.md` P2, T5c–e, T6. Not re-run: changing Android permissions on these phones was not allowed today |
| 6 | Map: markers and avatars | **PASS physically** | Pins described by TalkBack text with name, freshness, precision. People above your own dot (V-D2) is in the build but was not seen: nobody stood where the owner was |
| 7 | Clustering (three or more people) | **PASS unit-only** | Only two people exist. `PeopleClustersTest`, including people a zoom cannot part (V-D2) |
| 8 | Bottom sheet: heights, drag, scope switch, list selects marker | **PASS physically** | Tap and drag both ways; scope "Test" shows only Tehmina and You (no Family leak); after opening a person from the list, Back shows them selected on the map ("View Tehmina · Close"; V-D4 fix seen on the new build) |
| 9 | Person screen from pin and from list | **PASS physically** | Both routes, both phones |
| 10 | Person screen: header, map preview, battery, address | **PASS physically** | "Recent, updated 42s ago", "Approximate, about a neighbourhood", "Battery 58%, charging", an area name ("Near …") and no saved place for an approximate position (V-D3 fix) |
| 11 | Route here | **PASS by code + 28 Nov** | Hands a `google.navigation:` intent to the Google Maps app; no Cirava API call, no paid quota. Not started today (the brief asks first) |
| 12 | Message, Notifications | **PASS physically** | On the Infinix: Message opened Cirava's own conversation with Arham (nothing typed or sent); Notifications opened Cirava's notification settings |
| 13 | Call | **NOT TESTED today** | Placing a call from another person's account was not authorised; the call flow passed on two phones on 28 Nov |
| 14 | Recent places (history) | **PASS physically** | Xiaomi → Tehmina: "since Sat 18:17", her grant's start, one area-level stop "Sat 18:27 – 07:57 · 13 h 30 min". Infinix → Arham: "since 8:00 AM" (the grant re-created 03:00:03), "No stops yet": nothing before the grant shown. Server audit `HistoryViewed` c57698 → 065b82 in 1e4a5c, no coordinate |
| 15 | Battery | **PASS physically** | Both directions ("58%, charging", "67%, charging"); server stores level, charging and time with the point (`battery_at = captured_at`) |
| 16 | Profile photos | **PASS physically** | A plain TEST image (owner's choice) set on the owner's account: server v1, 4,743 bytes, no Exif block; the Infinix's Messages list showed the TEST avatar; removed → server 0 rows, the Infinix back to initials; the image deleted from the Xiaomi afterwards |
| 17 | Pause removes the point; resume | **PASS physically** | Pause 03:01:31 → server deleted the owner's latest point, `PublishingStopped` 03:01:32, grant kept; by 03:01:43 the Infinix showed "Arham · Stopped sharing" and no pin. Resume 03:02:19 → point received 03:02:19; the Infinix showed him again with the fix's true age |
| 18 | Stale | **PASS physically** (label) · **by code** (fade) | Infinix in the background from 01:59; her last point 01:56:08; the Xiaomi showed "Aging · 22 min ago" at 02:18 and "Stale · 30 min ago" at 02:26:26, pin description "stale". The pin's 55 % opacity is in code; FLAG_SECURE prevents a picture |
| 19 | Expiry | **PASS unit-only** | No expiry test on a real person's account (brief). Backend `expireDue` and grant-policy tests |
| 20 | Unauthorized reads (location, history, photo) | **PASS unit-only** | Backend tests: no grant, own trail via this door, unknown id, wrong direction, after revoke → 404; photo to a stranger or former circle-mate → 404 |
| 21 | "What is shared" | **PASS physically** | Xiaomi: "Sharing approximately, 1 person can see you"; paused: "Nobody sees your location until you turn it back on" |
| 22 | Visual review | **Partial** | Screens that allow capture (Messages) were looked at; map and person screens only through text (FLAG_SECURE) |
| 23 | Person screen says until when (V-D6) | **PASS physically** | `4caa2b2` on the Xiaomi: "Until you stop"; a 1-hour grant read "Until 09:26" (local, 24-hour phone); restored to until-stopped at 03:26:27 |

## 3. Defects found and fixed

| Id | Defect | Fix | Branch |
|---|---|---|---|
| V-D1 | "Sharing live" (2-minute window) beside a "Recent, 1 min ago" badge (30-second window) | One window | fix branch |
| V-D2 | Your own dot drawn over a person at the same place, who could then not be tapped; a group that zoom cannot part zoomed for ever | People above your dot; such a group offers names | fix branch |
| V-D3 | "At Arhams Home" claimed from an approximate position | No place from an approximate position | fix branch |
| V-D4 | Tapping a person in the list did not select them on the map | Selects and centres them | fix branch |
| V-D5 | XOS froze Cirava in the background with its foreground location service running; positions stopped silently at 01:56 (`Usf_Hiber freeze uid … com.cirava.app`) | Sharing settings now explain it and open Android's battery-saving list (shown on the Infinix; not tapped: her phone, her choice) | feature branch |
| V-D6 | After choosing "1 hour", the person screen said only "can see your location", not until when | "Until 9:12 AM" / "Until you stop" under it | feature branch |

## 4. Automated tests (fresh, 29 Nov)

| Suite | Result |
|---|---|
| Backend (Testcontainers PostgreSQL + Redis) | 432 / 432 |
| App unit | 607 / 607 on `c21cc02`; map tests 16 / 16 with the V-D6 change; `4caa2b2` compiles and passes lint (its other change is a parameter order and a KTX call) |
| Release lint | 0 issues on `4caa2b2` (two warnings from the day's code fixed first) |
| APK and manifest audits | pass (both APKs) |
| Instrumented | **NOT TESTED**: they would install test packages on the owner's primary phone; the brief says preserve its data |

## 5. Production backend deploy (owner's yes, 29 Nov)

| Step | Result |
|---|---|
| What | `c21cc02`: battery on the latest point (V026), `HistoryViewed` audit action (V026), `profile_photos` (V027), the recent-places and photo routes. No other backend change since the deployed `e004dea` |
| Why first | The server reads publish bodies strictly, so a phone sending the new battery fields to the old server would have been refused and stopped sharing. Today's phones read the new server's extra fields without trouble |
| Backup | `cirava-20261129T024255Z.dump` taken before; previous build kept as `prebuilt/app.prev-e004dea` (rollback: move it back and `up -d`) |
| Result | 02:44 UTC: migrations 026 and 027 applied, `backend.started profile=Production`, `/health/ready` 200 locally and on the public address; both phones published to it within minutes |
| Migrations | Both only add (columns, a table, one widened check); nothing is rewritten or dropped |

## 6. State left behind

- Owner → Tehmina in Test: **until stopped** again (a new grant from 03:26:27: her view of his recent places now starts there).
  Tehmina → owner: untouched since 28 Nov. Family: untouched.
- Owner's sharing on, approximately, as before. No profile photo on either account; the TEST image deleted from the Xiaomi.
- Both phones on `4caa2b2`, data kept. The Infinix's battery setting unchanged (the new hint is shown there; tapping it is
  her choice).

## 7. Answers

1. **What physically worked:** install over existing data on both phones; durations (UI equals server); map, sheet and
   scope (no Family leak); the person screen from pin and list, with battery, area address, recent places only since the
   grant, Message and Notifications; pause removing the point within seconds and resume restoring it; stale after 30
   minutes with an honest age; profile photo set, seen on the other phone, removed everywhere; the "until" line; the
   battery-saving hint on the phone that needs it.
2. **What failed:** nothing open. Six defects were found on the phones (V-D1–V-D6) and fixed with tests. One limit
   remains outside Cirava's code: XOS can freeze Cirava in the background with its foreground service running; Cirava
   now says so and points to the setting, but only the phone's owner can change it.
3. **Only unit-tested:** clustering of three or more people, grant expiry, refusals to people without a grant (location,
   recent places, photos), the stale pin's fade.
4. **Blocked or not tested:** several recipients (two accounts only); set-up after create / join (new circle or join not
   allowed today); permission flows re-run (settings not to be changed; passed on 28 Nov); Call (another person's
   account); instrumented tests (would install test packages on the primary phone).
5. **Ready for the next phase?** Yes for a release candidate built from these branches, once the owner approves merging
   `fix/map-first-device-defects` and `feature/people-details` into master. Before Play: the privacy page on the live site
   must be updated from the repo copy (it describes photos, battery and recent places, which production now serves), the
   Play data-safety form re-answered (photos), and the background-location declaration done.
