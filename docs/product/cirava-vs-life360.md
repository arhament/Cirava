# Cirava vs Life360: feature-by-feature comparison

Written 5 Dec 2026 from the repository on branch `claude/suspicious-lalande-14dba4` (master `112e5b5` lineage) and
public Life360 sources. This document helps decide what to build. It does **not** give permission to copy Life360's
name, branding, wording, screens or look. Cirava competes on features, trust and quality.

## How to read it

- **Cirava column.** Taken from the code and `docs/`, with the file or record named. "Built" means the code is
  wired in and covered by unit tests. "Seen" means it was seen working on a real phone against production, using the
  evidence records in `docs/ops/`. Where something was seen on only one phone, the row says so.
- **Life360 column.** Taken from Life360's own pages or from press reports, cited as `[Ln]` (sources at the end). I
  read them through search results on 5 Dec 2026. Life360's pages contradict each other on several points, such as
  which tier includes crash detection and how many days of history Silver keeps; where they do, the row says so.
  Re-check a source before putting any claim in marketing.
- **Verdict**, from the point of view of a family choosing an app today:
  - **Ahead**: Cirava does it better, or Life360 lacks it.
  - **On par**: about the same for the user.
  - **Behind**: Life360 does it and Cirava does not, or does it worse.
  - The tag `(low confidence)` marks a verdict where evidence is thin on one side.

## Summary

| Area | Verdict | One line |
|---|---|---|
| Live location | On par | Both show live positions. Cirava says honestly how old a position is; Life360 has the bigger install base and tuning |
| Location history | **Behind** | Cirava keeps 1 day of "recent places" from the grant's start; Life360 keeps 2–30 days by tier |
| Places and geofences | **Behind** | Cirava's places are private to each phone. Arrival and departure alerts exist only as automations the person writes about themself. Life360's main feature is place alerts that others can set up for a person |
| Check-ins | Ahead / behind (split) | Cirava has timed safety check-ins that the server watches; Life360 has none. Life360 has a one-tap "I'm here" check-in and parent-set "no-show" alerts; Cirava has neither |
| SOS | **Behind** | Cirava's alert reaches the circle and contacts who use Cirava. It sends no location, and contacts without Cirava get nothing, because neither SMS nor email is configured. Life360 sends a text and the location to contacts, on the free tier |
| Crash detection | **Behind** | Cirava has none (by design until its limits can be stated honestly); Life360 detects crashes on all tiers and adds dispatch on paid tiers |
| Driving safety | Behind on features, ahead on privacy | Cirava has a driving mode the person starts, shares presence and keeps no speeds or routes. Life360 has paid driver reports (speeding, phone use, braking) |
| Messaging and calls | **Ahead** | Cirava has circle and 1:1 chat, edits, reactions, receipts and calls. Life360 replaced its chat with buttons that open the phone's own SMS and dialler, plus emoji "quick notes" |
| Family coordination | **Ahead** | Cirava has a planner (gatherings, tasks, lists, birthdays, announcements) and automations; Life360 has nothing comparable |
| Battery | On par (low confidence) | Cirava's battery cost is measured (0.5 mAh/h at idle in a lab check) and it shows each person's battery; neither side has independent numbers in the field |
| Privacy and data | **Ahead** | Cirava sells no data, runs no ads, records who viewed a person and offers export and deletion. Life360 shows personalised ads by default and has a documented history of selling data |
| Onboarding and UX | On par | Cirava signs in by email code or passkey, with no phone number, and opens on the map. Life360's onboarding is mature, but it needs a phone number and its invite codes expire after 72 h |
| Accessibility | On par (low confidence) | Cirava has automated checks; nobody has done a TalkBack walkthrough. No current public evidence either way for Life360 |
| Pricing | **Ahead** | Everything in Cirava is free today, and its rule is that safety is never paywalled. Life360 puts place alerts, history and dispatch behind tiers of US$7.99–24.99 a month |
| Platform reach | **Far behind** | Cirava is Android only, English only, with no iOS, web or watch app. Life360 runs on iOS and Android, adds Tile and pet trackers, and has a limited Apple Watch app |

**Bottom line.** Cirava wins on trust, privacy, coordination and messaging. It loses on the *safety basics a parent
expects on day one*: SOS that reaches people who don't use the app and shows where you are, arrival alerts for places,
and history. It also loses heavily on platform reach. iOS is the largest gap, but it is a separate product effort,
not a feature (see §3).

**Update, 5 Dec 2026.** ★1–★4 below are now built on a branch (see "Built this round" in §2). The verdicts above
describe the app people have today and change only when the owner approves the merge and the deploy. Once live, SOS
moves to On par for contacts reached by email and for location (still no SMS, crash detection or dispatch), and
places to On par for "tell my circle", still Behind on alerts that others set up for a person.

---

## 1. Detailed comparison

### 1.1 Live location and history

| Capability | Cirava (evidence) | Life360 | Verdict |
|---|---|---|---|
| Live position of circle members | Built and seen on two phones (`docs/ops/map-first-real-device-verification-2026-11-29.md`). WebSocket updates; avatar markers that cluster when crowded (`features/map/PeopleClusters.kt`) | Core feature on every tier [L2] | On par |
| Honest freshness | Each position carries its capture time, accuracy and live/recent/stale state. Stale members are drawn faded at their last position. "Stale while sharing" is fixed (V-D7, `final-play-readiness-2026-11-29.md` §0) (ADR 0009) | Users widely complain that positions are stale but shown as current (`COMPETITIVE_ANALYSIS.md`, aggregated reviews) | **Ahead** |
| Background sharing | Opt-in persistent sharing with a foreground service and boot restart (ADR 0054). Update rate adapts to movement; a still phone uploads every 10 min | Background "Always" location; Life360 tells users to open the app every two days so it does not "sleep" [L18] | On par |
| Sharing durations | 1 h / 8 h / 24 h / until I stop, per person and per circle (`docs/ux/map-first-sharing-2026-11-28.md`) | Per-circle on/off; temporary sharing with a chosen duration (Mar 2026) [L8][L19] | On par |
| Approximate sharing | "Share approximately" is a first-class choice that is never shown as degraded (`LocationPrecision.Approximate`) | "Bubbles": a radius for a limited time; circle members are notified and can "pop" it [L14] | **Ahead** (no one can override the person's choice) |
| Temporary groups | Temporary circles with a visible countdown that end sharing automatically (ADR 0006) | Temporary Circles with a built-in expiry [L19] | On par |
| Location history | "Recent places" for the last **1 day**, and only since the grant began (`LocationService.kt` retention `Duration.ofDays(1)`) | Free 2 days; Silver 2 or 7 days (sources differ); Gold/Platinum 30 days [L1][L2] | **Behind** |
| Who viewed my location | A view audit the person cannot switch off, recorded without coordinates (ADR 0003) | No equivalent found | **Ahead** |
| Sharing with people without the app | None. Everyone must install Cirava | Temporary sharing with non-members (Mar 2026 post) [L19] | **Behind** |

### 1.2 Places and geofences

| Capability | Cirava | Life360 | Verdict |
|---|---|---|---|
| Saved places | Home / School / Work and any others, private and encrypted on the phone; search through Places API (New) (ADR 0015, `features/place`) | Places from 250 ft to 2 mi; only the creator edits them [L16] | On par |
| Arrival / departure alerts **to others** | Only if the person writes an automation about themself: "When I get to *Home*, tell *Family*". The place is sent to the server only as an id, never as coordinates (`PlaceGeofenceWatcher.kt`, ADR 0048). There is no one-step way to switch it on from a place | The headline feature: per-member "Arrives / Leaves" toggles on each place, set by any circle member [L16]. Free tier 2 places; unlimited from Gold [L1] | **Behind** on ease of use. Cirava's consent model, where the person being watched turns it on, is the better design, but nobody finds it |
| Geofence engine | Runs on the existing location stream with no second location system; measured cost (Phase 17) | Platform geofences plus server logic (not public) | On par (low confidence) |
| "Didn't arrive by" alerts | A check-in can end itself on arrival at a saved place, and the server raises an alert if the deadline passes; set by the traveller | "No Show" alerts: a watcher picks a place and a time, optionally on chosen weekdays; free in the US [L15] | **Behind** for routine schedules (Cirava has no recurrence and no watcher-requested version) |

### 1.3 Check-ins

| Capability | Cirava | Life360 | Verdict |
|---|---|---|---|
| Timed safety check-in ("tell them if I don't confirm by …") | Built and seen. The server watches the deadline, so a dead phone still raises the alert (ADR 0020). Urgent channel, which overrides quiet hours | No equivalent found | **Ahead** |
| One-tap "I'm here" (share where I am now) | None; the map's "Check in" pill starts a timed check-in | "Check In" shares your current or a named location, even when sharing is off [L8] | **Behind** (small) |

### 1.4 SOS, crash and driving safety

| Capability | Cirava | Life360 | Verdict |
|---|---|---|---|
| Ask for help: circle | Built and seen; a confirmation dialog first; push on the safety channel; acknowledgements (`SafetyService.kt`) | A 10-second countdown, then push to the circle, as a critical alert that sounds on silent [L3] | On par |
| Ask for help: location | **Not sent.** The alert screen says the position is on the map "only if they share with you" (`SafetyAlertScreen.kt`) | Shares location in **every** circle, even where sharing is off [L8][L14] | **Behind** |
| Ask for help: contacts who don't use the app | **Nothing reaches them in production.** SMS needs Twilio (not configured); an email-only contact is recorded as "awaiting capability" because no email channel exists (`EmergencyContactService.kt` l.287) | Text messages to emergency contacts on the free tier [L3] | **Behind (critical)** |
| Professional dispatch | Never; the app says so (PRODUCT gate) | 24/7 dispatch on Gold/Platinum [L4] | Behind (deliberate; this needs a contracted partner) |
| Crash detection | None | On all tiers per Life360's driving page (older pages disagree); above about 25 mph; stated limits [L5][L6] | **Behind** |
| Driver reports | Driving mode the person starts; presence shared with one circle; no speed or route kept (ADRs 0023–0026) | Speeding, phone use, hard braking and rapid acceleration, on paid tiers [L5] | Behind on features; **ahead on privacy** |
| Route deviation | One Important alert when a watched journey goes 500 m off route for 5 min (ADR 0047) | No equivalent found | Ahead (low confidence) |
| Roadside / theft / ID protection | None | Platinum: towing, stolen-funds reimbursement, disaster response [L1] | Behind (out of scope: these are insurance products) |

### 1.5 Messaging

| Capability | Cirava | Life360 | Verdict |
|---|---|---|---|
| Circle and 1:1 chat | Built; edit, delete, reactions, read receipts (off by default), drafts, pin, mute, archive; the server is authoritative; offline queue (ADRs 0027–0030, 0045) | In-app chat replaced by call/text buttons that open the phone's own apps, plus emoji "Quick Notes" [L7] | **Ahead** |
| Voice and video calls | 1:1 WebRTC calls with a TURN relay; seen between the two phones on 28 Nov | Opens the phone's dialler [L7] | **Ahead** |
| Report and block | Built and seen; moderation CLI on the server (V028–V031) | Not researched | n/a |
| End-to-end encryption | No (stated in the listing and the privacy page). Call media is encrypted | Not applicable | n/a |

### 1.6 Battery, privacy and data handling

| Capability | Cirava | Life360 | Verdict |
|---|---|---|---|
| Battery cost | The sampling policy adapts to demand and movement. Lab check: about 0.5 mAh/h above idle (Phase 17 gate). Not yet measured on battery overnight under Doze (`final-play-readiness` §9) | Life360 claims "one of the lowest battery drains"; high-accuracy GPS in transit [L18]. Third parties report 15–25 % faster drain (`COMPETITIVE_ANALYSIS.md`) | On par (low confidence) |
| Member battery shown | Yes, with its age and charging state (V026, `PersonScreen.kt`) | Yes (App Store listing and reviews [L2]) | On par |
| Data sale and ads | None, ever (PRODUCT "never" list; privacy page) | Personalised ads on by default, with an opt-out [L11]; audience segments sold through LiveRamp (Capitol Forum, Jun 2025) [L12]; precise location sold to brokers until 2021–22 [L13] | **Ahead** |
| Data rights | In-app summary with live counts, one-file export, trail deletion, account deletion with a grace period, retention stated per table (ADR 0051, `docs/privacy/data-inventory.md`) | A privacy-choices page; turning sharing off "does not delete history" [L8] | **Ahead** |
| Consent model | Mutual by default; being in a circle shares nothing; grants per person; blocking revokes them (ADR 0003, `docs/security/blocking-policy.md`) | Being in a circle means sharing, by design; Check In and SOS override "off" [L8] | **Ahead** |

### 1.7 Onboarding and UX

| Capability | Cirava | Life360 | Verdict |
|---|---|---|---|
| Sign-up | Email code or passkey; no password and no phone number (ADR 0004) | Phone number and email; SMS code [L17] | Ahead (no phone number needed) |
| Invites | One-time link valid 7 days, sent through any app; joiners confirmed by an admin (`CircleService.kt`) | 6-character code valid 72 h [L17] | On par |
| First run | Opens on the map; a set-up screen after creating or joining a circle; an invite card on the map; battery-saving hint for OEM power managers | Mature, with permission coaching [L18] | On par |
| Home-screen shortcut or widget | None | Not researched | n/a |

### 1.8 Accessibility

| Capability | Cirava | Life360 | Verdict |
|---|---|---|---|
| Screen reader | Every control labelled (automated audit); headings; spoken tab state; the map has a text alternative in its sheet (`docs/a11y/accessibility-review.md`). **No person has done a TalkBack walkthrough** | Only an old VoiceOver review from the iOS 9 era: "mostly works" [L20] | On par (low confidence) |
| Large text, contrast, motion | Tested at 200 % font; contrast ≥ 4.5:1 in tests; honours "Remove animations" in code (not seen on a phone) | Unknown | On par (low confidence) |

### 1.9 Pricing and tiers

| | Cirava | Life360 |
|---|---|---|
| Free | Everything. Billing is built (ADR 0052) but not enforced; Plus would gate only the assistant and more than three automations; **safety is never paywalled** | Live map, 2 place alerts, 2 days of history, SOS to contacts, crash detection [L1][L5] |
| Paid | None on sale | US$7.99 / 14.99 / 24.99 a month (Silver / Gold / Platinum), per circle; 7-day trial [L1][L2] |
| Verdict | **Ahead** for families; how Cirava pays for itself is an open question for the owner | |

### 1.10 Platform reach

| Capability | Cirava | Life360 | Verdict |
|---|---|---|---|
| Android | minSdk 28, targetSdk 37 | Yes | On par |
| iOS | None | Yes [L9] | **Far behind** |
| Web / desktop | None | None (phones only) [L9] | On par |
| Watch | None | Apple Watch app, limited (no SOS dispatch or crash detection), not officially supported [L10] | Behind (small) |
| Trackers and pets | None | Tile trackers; pet GPS in Gold/Platinum (US) [L21] | Behind (out of scope) |
| Languages | English only (Urdu drafts not reviewed) | Many locales (localised sites [L1]) | **Behind** |

---

## 2. Gaps, ranked by user impact and effort

Impact: how much a family choosing an app would notice. Effort: S = days, M = 1–2 weeks, L = a month or more, XL = a
separate product. Rows marked ★ are proposed for this round.

| # | Gap | Impact | Effort | Why this rank |
|---|---|---|---|---|
| ★1 | **SOS reaches contacts who don't use Cirava** by email: the server sends through Brevo, which it already uses for sign-in codes, so there is no new cost. Each contact gets a one-time notice ("X listed you as an emergency contact") with an unsubscribe link; a contact who unsubscribes is never emailed again | Very high: today a listed contact without Cirava gets *nothing* | M | The biggest safety hole, and the fix uses infrastructure Cirava already runs. SMS stays off because it costs money |
| ★2 | **SOS can show where you are.** The "Ask for help" dialog gets a switch, on by default, "Let *circle* see where I am for the next hour". Pressing Send creates an ordinary time-limited location grant to that circle and turns sharing on. The person consents at the moment they press, and can switch it off before sending | High | S | Cirava's consent model survives: the person chooses. The grant ends by itself; no hidden override |
| ★3 | **Arrival and departure alerts in one step.** On a saved place: "Tell *circle* when I arrive / leave" switches. They create or remove the matching automation, using the existing engine and consent; the place is still sent only as an id | High: the most-used Life360 feature | S | The engine exists; only the path to it is missing |
| ★4 | **One-tap "I'm here"**: post "*Name* checked in at *place / approximate area*" to a circle's conversation, without starting sharing | Medium | S | Cheap and familiar; it uses messaging Cirava already has |
| 5 | Recurring "expected arrival" (no-show) for routines such as school, set by the traveller or requested by a parent and accepted by the traveller | Medium–high | M | Needs a recurrence model on check-ins and a request/accept step |
| 6 | Longer history, opt-in per sharer (for example 7 days) | Medium | M | Retention and privacy pages, the Data Safety form and storage all change; this is the owner's privacy call |
| 7 | Share with someone who has no app (an expiring web link) | Medium | M–L | Needs a security review and a public web page; Life360 shipped it only in 2026 |
| 8 | Home-screen "Ask for help" shortcut | Medium | S | Low risk; launcher shortcut only |
| 9 | Crash detection | High in marketing, uncertain in real life | L | Needs motion sensors in the background, a lot of false-positive work and plainly stated limits (PRODUCT gate 11) |
| 10 | Urdu and other languages | Medium (market-dependent) | M per language | Strings are ready; needs reviewed translations |
| 11 | iOS app | Very high (mixed-platform families) | XL | A separate product; the backend and shared contract are ready for it |
| 12 | Driver reports (speed, braking, phone use) | Medium | L | Conflicts with Cirava's choice to keep no speeds or routes; build only if the owner changes that rule |
| — | Dispatch, roadside, insurance, trackers | — | — | Out of scope: these need contracted partners or hardware |

### Built this round (5 Dec 2026, branch `claude/suspicious-lalande-14dba4`; not merged, not deployed)

The owner approved ★1–★4 and a usability review. All four are built with tests. None of it reaches a phone or the
server until the owner approves a merge and a deploy, and the backend part must deploy **after** the refresh-token fix
(V033/V034 on `claude/nostalgic-lederberg-5d1edc`), because its migration is V035.

| # | What shipped on the branch | Where it differs from the proposal |
|---|---|---|
| ★1 | The server emails a contact who has an address and no Cirava account. Order: a text first when a number exists and texting is configured, otherwise the email. The contact gets one notice when added ("*X* added you as an emergency contact on Cirava", saying Cirava does not contact emergency services), then an email per alert (who, why, when in UTC, the owner's email to reply to; **no location**). Every email has a stop link; the link's page changes nothing until a button is pressed, because mail scanners open links. A stop is stored as a hash of the address and applies to every owner. The owner sees "They asked Cirava not to email them" on that contact. The app's contacts screen now says which channels this deployment really has, and the add/edit dialog says the contact will get one email. Can be switched off with `CIRAVA_CONTACT_EMAIL_ALERTS=false` | None |
| ★2 | "Ask for help" has a switch, on by default: "Let *circle* see where I am for the next hour". Sending the alert comes first; the grant follows, to each active member, and turns sharing on. The result says how many can see the person, or that it failed and to tell them directly. A longer grant that already exists is kept (the server never shortens one) | None |
| ★3 | A saved place's screen has "Tell *circle* when I arrive" and "…when I leave" switches per circle. On creates the rule (or re-enables a matching one); off deletes it; a rule the person wrote in the builder with the same trigger counts as on. Deleting the place deletes these rules | **The message names the place.** The rule sends "Arrived at *Home*" / "Left *Home*" into the circle chat. The existing "notify the circle" action deliberately names nothing, which made the alert almost useless. So the place's *name* now reaches the server inside the rule and the message; its coordinate still never leaves the phone. The switch shows the exact sentence before it is turned on, and the delete-place text no longer says the place "was never anywhere else" |
| ★4 | Safety screen: "Send “I'm here”" posts "I'm at *Home*." or "I'm here and okay." to the circle's chat. With one circle it is one tap; with several it asks which | **No "approximate area".** It names a saved place only when the phone saw itself arrive there (the geofence watcher's own state), and otherwise names nothing. Reverse-geocoding a position into text would put an address in a chat message the person did not write |

### Usability review of existing features (5 Dec 2026)

Read through the screens these changes touch, looking for what would confuse or mislead a person. Fixed on the branch:

- The alert screen said "This alert carries no location", which ★2 makes untrue; it now says the person may have
  shared for an hour and to check the map.
- The emergency-contacts screen promised nothing to a contact with only an email, and gave no next step for a
  phone-only contact when texting is off. Each contact's line now says how they will be reached, or what to add.
- The add/edit contact dialog now says, before saving, that a contact without Cirava gets one email.
- Arrival alerts existed only behind a four-step automation builder; ★3 puts them where people look, on the place.
- "Check-in" meant only the timed safety check-in; the everyday "I got here" had no button (★4).
- The "Recent" alert rows on the Safety screen were bare lines of text, hard to tap; they are now full-width 48 dp rows.

Found and not fixed (follow-ups): emergency contacts are reordered with Up/Down buttons, one step at a time; the
automations builder names places "a place" because place names are private to the phone; nobody has done a TalkBack
walkthrough of the new switches yet (they are built as single toggleable rows with a name, which is the accessible
pattern, but that is not the same as testing it).

---

## 3. What this comparison does not claim

- That Cirava's battery cost is lower than Life360's: neither has been measured on the same phone.
- That Life360 lacks a feature where the row says "no equivalent found": I did not audit its whole app.
- That Cirava's privacy advantage is legally reviewed: the privacy policy still awaits a legal reading (launch
  checklist E14).

## Sources (Life360)

Read through web search results on 5 Dec 2026. Life360 pages differ by region and change often.

- [L1] Life360, *Plans & pricing* — https://www.life360.com/en-gb/plans-pricing ; regional variants https://www.life360.com/plans-pricing-ap
- [L2] Life360 on the App Store — https://apps.apple.com/us/app/-/id384830320
- [L3] Life360 Support, *SOS* — https://support.life360.com/hc/en-us/articles/23053474049687
- [L4] Life360, *SOS alerts with emergency dispatch* — https://www.life360.com/learn/sos-alerts-with-emergency-dispatch
- [L5] Life360, *Driving safety* — https://www.life360.com/en-us/driving-safety/
- [L6] Life360, *Driver Protect launch* — https://www.life360.com/press/life360-launches-driver-protect-bringing-auto-crash-detection-and-family-driving-analysis-to-the-smartphone
- [L7] Life360 Support, *Quick Notes* (messaging) — https://support.life360.com/hc/en-us/articles/23053398261399-Messaging-Quick-Notes
- [L8] Life360 Support, *Share My Location* — https://support.life360.com/hc/en-us/articles/23053695148823-Share-My-Location
- [L9] Life360 Support, *Device OS requirements* — https://support.life360.com/hc/en-us/articles/23053708235159
- [L10] Life360 Support, *Connect an Apple Watch* — https://support.life360.com/hc/en-us/articles/41432645187351-Connect-an-Apple-Watch-to-the-Life360-App
- [L11] Life360, *Responsible advertising* — https://www.life360.com/trust-safety/responsible-advertising
- [L12] The Capitol Forum, *Life360 … selling datasets … on LiveRamp's Data Marketplace*, Jun 2025 — https://thecapitolforum.com/life360-family-safety-app-selling-datasets-based-on-users-personal-information-2/
- [L13] The Markup, 6 Dec 2021 and 2022 follow-ups (see `COMPETITIVE_ANALYSIS.md`)
- [L14] Life360 Support, *Bubbles* — https://support.life360.com/hc/en-us/articles/23053376685463-Life360-Bubbles-Feature ; TechCrunch, 12 Oct 2020 — https://techcrunch.com/2020/10/12/family-tracking-app-life360-launches-bubbles-a-location-sharing-feature-inspired-by-teens-on-tiktok
- [L15] TechCrunch, *Life360 adds a new no-show notification*, 20 Aug 2025 — https://techcrunch.com/2025/08/20/life360-adds-a-new-no-show-notification-to-its-app ; Life360 blog — https://www.life360.com/blog/life360-no-show-alerts
- [L16] Life360, *Place alerts* — https://www.life360.com/learn/check-in-with-life360-place-alerts
- [L17] Life360 Support, *Join a Circle* — https://support.life360.com/hc/en-us/articles/23053441527319-Join-a-Circle ; *Create an account* — https://support.life360.com/hc/en-us/articles/23053525850519
- [L18] Life360 Support, *Battery usage* — https://support.life360.com/hc/en-us/articles/23053716563223-Life360-and-Battery-Usage ; *Permission settings* — https://support.life360.com/hc/en-us/articles/23053398402839
- [L19] Life360 Support, *Temporary Circles* — https://support.life360.com/hc/en-us/articles/42293939193495-Temporary-Circles ; blog, *Temporary location sharing*, 30 Mar 2026 — https://www.life360.com/blog/temporary-location-sharing
- [L20] AppleVis, *Life360* (old VoiceOver review) — https://applevis.com/apps/ios/social-networking/life360-find-family-friends
- [L21] Life360, *Pet GPS*, Oct 2025 — https://www.life360.com/blog/life360-pet-gps ; *Tile in memberships* — https://www.life360.com/en-nz/press/life360-levels-up-memberships-with-the-inclusion-of-tile
