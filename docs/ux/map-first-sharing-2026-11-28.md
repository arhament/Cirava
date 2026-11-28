# Map-first location sharing: audit and plan (28 November 2026)

The owner's request: a new person should understand sharing, choose who sees them and land on a map of their
people, without finding *You → Your location*; tapping a person opens that person. The Life360 screenshots are an
interaction reference only; Cirava keeps its teal/coral identity and its privacy model.

## Audit of what exists (master `2a554f3`, read from the code and the Infinix test account)

Screenshots were taken on the Infinix (the test account, Test circle) and kept outside the repository (they show a
real person's account; the email address and coordinates are blacked out). **The map cannot be captured**: Cirava
marks it private (`FLAG_SECURE`), so Android blanks every screenshot of it; its layout below is read from the
accessibility tree.

| Area | What exists | Gap against the request |
|---|---|---|
| Map screen (`MapScreen.kt`) | Full-screen Google map; a two-height draggable sheet (peek/full); a circle switcher pill ("Everyone" or one circle); Check in / Safety pills; recenter / everyone / save-spot buttons; the sheet lists **On this map** (people with age and freshness), **You**, **Places** | Nothing invites a person who does not share. Tapping a person only centres the map. |
| Selected marker card | For any selected marker: name, freshness, and **Route here · Share a trip · Close**, directly on the main map | Route here belongs only to a person's own screen |
| Member markers (`GoogleMapAdapter.kt`) | One coloured circle per person with their **initial**; translucent when stale or last-known; accuracy ring, dashed when approximate | No clustering: people at one spot overlap. No photos exist in Cirava at all (see below) |
| Avatars (`PersonAvatar`) | Initials on a per-person colour tone, used in lists | No profile photos: there is no upload, storage or contract for one |
| People's data (`MemberLocationDto`) | Position, capture time, accuracy, precision, freshness, activity | **No battery level** (not collected, not in the contract), no address (no reverse geocoding, by cost and privacy choice) |
| Person screen | **None**: no route for one person | To be built |
| Sharing set-up | Only *You → Your location*; durations 15 min / 1 h / until I stop; one person at a time | No guided set-up after creating or joining a circle; no "everyone"; no 8 h / 24 h |
| Grants (server, `LocationService.grant/revoke`) | One grant per person per circle, 1 minute to 30 days or open-ended; revocable only by the person who gave it; expiry checked on every read; an existing live grant is returned as is | Fits the request as it is. Changing a duration means stop + share again |
| Publishing preference (ADR 0054) | Per-account decision Not chosen / On / Paused, separate from grants | Already the A/B distinction asked for |
| Circle screen "What is shared" | Reads a **local, pre-server grant store** | **Defect**: says "they can't see your location · you can't see theirs" while both share (seen on both phones) |
| History | The server keeps a one-day trail, readable only by its owner (privacy export) | No viewer may read another person's history: a person screen cannot show visits without a new, consented server feature |
| Place recognition | Geofences on a person's own phone, for their own automations | A viewer can only match a position to a **circle place** both can see; "arrived at / since" needs history |
| Calls, messages | Calls ride a conversation; direct conversations exist (`startDirect`) | Reusable from a person screen |

## Proposed flow

1. **After creating or joining a circle**, Cirava opens *Share your location* (a new screen, not settings):
   what sharing does; who in this circle could see them (named); **Everyone in <circle>** or chosen people;
   **1 hour · 8 hours · 24 hours · Until I stop**; **Share** → Cirava's disclosure (existing, Play wording) →
   Android's location prompt → the background step (existing card) → a confirmation naming exactly who can now see
   them → **Go to the map**. **Not now** goes to the map and changes nothing.
2. **Map**: while the person shares with nobody, a prominent card at the top of the sheet, *Share your location with
   your circle*, opens the same screen. People rows show avatar, name, status (live / approximate / stale /
   offline / paused) and age, and a circle place when they are at one. Tapping a row or a marker opens the person.
   No Route here on the map; a selected person shows only **View <name>**.
3. **Markers**: avatar markers in each person's tone; people closer together than the markers' size at the current
   zoom are drawn as one **cluster** (initials of up to three, and a count); tapping a cluster zooms in to separate
   them.
4. **Person screen**: avatar, name, status and last-update time, approximate/precise, the circle place they are at
   if any, a map of their position, and actions **Route here · Message · Call · Notifications**. What Cirava does
   not have is said, not faked: battery ("not shared by Cirava"), history ("not available").
5. **Sharing controls** (Your location and the set-up screen): add people, remove one person, change a duration
   (stop + share), all without touching the publishing preference.

## Not in this change (each needs a decision, a server change and a deploy)

- **Battery level**: a new field the sharer's phone would send and viewers would see; a privacy and Play data-safety
  change.
- **Profile photos**: upload, storage, moderation and a contract; the avatars stay initials until then.
- **Location history / visited places for viewers**: a new consented server feature; not built.
- **Addresses**: reverse geocoding costs money per request (Google) and sends positions to a third party; not built.

## Increments

1. Durations 1 h / 8 h / 24 h / until I stop; share with everyone or chosen people; the circle screen reads the
   server's grants.
2. The set-up screen and its entry after create / join, and the map's invitation card.
3. Person screen; map rows and markers open it; Route here moves there.
4. Avatar markers and clustering.

Each with unit tests, then the whole journey on the two phones in the Test circle.

## Built (28 November, branch `claude/cool-kilby-ba0feb`, not merged)

| Commit | What |
|---|---|
| `d6d0eca` | Durations 1 h / 8 h / 24 h / until I stop; "Everyone in <circle>" (one grant each, a refusal stops nobody else); the circle screen's "What is shared" reads the server's grants |
| `85ae04f` | People offline or with location off stay on the map at their last known position, faded, "Stale" with the time last updated, never live. A person who paused or stopped sharing is still not shown (the server deletes their point, as the pause rule requires) |
| `4828440` | *Let your people know where you are* set-up after creating or joining a circle and from a map card; a person screen with Route here, Message, Call, Notifications, the place they are at, and your sharing with that one person; Route here removed from the main map for people |
| `8f5589e` + `d01024f` | Avatar markers in each person's tone and freshness ring; people closer than a marker's width at the current zoom are grouped (up to three avatars and a count), a tap zooms in until they separate |

Automated: app 592, shared 445 (all passing); release lint clean after the plural fix; release audit of the test
APK passed. New tests: sharing with many, durations, the circle screen following the server both ways, the person
view (position only when authorised, the place within 150 m), the map's invitation rule, the set-up's choices,
grouping (scale by zoom, street level and close in, order independence).

Not built, each needing a decision and a server change: battery level, profile photos, viewer history and visited
places, addresses.

## On the phones (28 November, test build `d01024f` on the Infinix; the owner's Xiaomi unchanged on 1.0 (5) as viewer)

| Scenario | Result | Seen |
|---|---|---|
| Map, sheet | Pass | Arham's marker and row ("Recent, updated 2 min ago"), no invitation card while sharing, nothing selected so no Route here |
| Tap a person's row | Pass | The person screen: "Recent, updated 2 min ago", "Approximate, about a neighbourhood", "Not at a saved place", a map, Route here · Message · Call · Notifications, "Arham can see your location · Stop", battery and history said to be not shared |
| Route here (person screen only) | Pass | Hands off to the phone's Google Maps |
| Message | Pass | Opens the direct conversation with Arham (created, empty) |
| Call | Pass, with a wording defect (fixed) | "Calling… ringing on their phone", cancelled at once from the Infinix; the ended call said "Someone in your circles" instead of the name: now keeps the name |
| Notifications | Pass | Opens Cirava's notification settings |
| Remove one recipient | Pass | Person screen Stop: "Arham can't see your location · Share"; the server's grant revoked |
| Map invitation | Pass | Card "Share your location with your circle · Set up sharing" appeared once nobody could see the Infinix |
| Set-up screen | Pass | "Let your people know where you are"; Everyone in Test / Arham ticked; 1 h · 8 h · 24 h · Until I stop; unticking disables Share; Share → Cirava's disclosure → Agree → "Arham can now see you · For: Until I stop" → Go to the map; the server holds the grant "until stopped"; the card is gone |
| Circle screen "What is shared" | Pass (was wrong) | "Arham: you're sharing your location with them · they're sharing theirs with you" |
| The other phone sees it | Pass | The Xiaomi shows the Infinix person "recent, approximate" |
| Activity wording | Defect (fixed) | "Driving 13 min ago ago": the age already says "ago" |
| Stale display | Not seen on a phone | A reading turns stale after 30 min; the Xiaomi kept sending, and it was not taken offline. Unit-tested |
| Grouping | Not seen on a phone | Needs three or more people; the Test circle has two. Unit-tested |
| Grant expiry | Not waited for | Server-side expiry is covered by the backend tests; the 1 h option was offered and the "until I stop" grant was used |
| Set-up after create/join | Not run on a phone | Would need a new circle or a new join; the same screen was reached from the map |

The Infinix was left as it was found: sharing with Arham until stopped, "Allow all the time" granted (as left
earlier today). The map cannot be screenshotted (Cirava marks it private); the set-up and confirmation screens were.
