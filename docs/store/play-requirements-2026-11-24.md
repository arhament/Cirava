# Google Play requirements, read from Google's pages on 24 November 2026

Read on that day from the pages named (none shows its own "last updated" date except where said). Re-read before
submitting: several change on **27 January 2027**.

| Requirement | What Google says | Cirava | Source |
|---|---|---|---|
| Account | US$25 once; 18 or over; identity check with a government ID and a card in your legal name; not refunded if invalid. Personal accounts must also verify an Android phone with the Play Console app | **Owner** | [6112435](https://support.google.com/googleplay/android-developer/answer/6112435) |
| Closed test before production | Personal accounts created after 13 November 2023: a closed test with **at least 12 testers opted in for 14 days without a break**, then *Apply for production*: how testers were found, whether they used every feature, what they said, what changed, how you decided it is ready. Review usually 7 days or less | **Owner** — the longest step | [14151465](https://support.google.com/googleplay/android-developer/answer/14151465) |
| Target API | New apps must target **API 36** since 31 August 2026 (the extension ended 1 November 2026) | Targets 37. Passes | [11926878](https://support.google.com/googleplay/android-developer/answer/11926878) |
| 16 KB pages | Updates that do not support them cannot be released from **1 February 2027** (native code, API 35+) | All 8 64-bit libraries are 16 KB aligned, in the ELF and in the zip (checked in the APK of f05a7e9; re-checked on the release candidate) | [page-sizes](https://developer.android.com/guide/practices/page-sizes) |
| **Precise location** | New. Apps targeting **API 37** must use the Android *location button* for one-off precise location, and any app that keeps `ACCESS_FINE_LOCATION` must submit a **precise-location declaration** saying which features need it and why coarse or the button is not enough. Available in November 2026, **mandatory 27 January 2027**. Allowed for a core, persistent feature the listing promotes; *live tracking* and *navigation* are on Google's list of uses | Cirava targets 37 and its core feature is continuous sharing the person starts, so it keeps the permission and declares it. Draft below | [17033915](https://support.google.com/googleplay/android-developer/answer/17033915), [16558241](https://support.google.com/googleplay/android-developer/answer/16558241) |
| Background location | `ACCESS_BACKGROUND_LOCATION` **or equivalent foreground-service use** must be core; prominent disclosure before the prompt, naming "location", "when the app is closed or not in use" and the feature; video of 30 s or less | The permission is not requested. Continuous sharing runs in a foreground service the person starts, shown in a notification with Stop. The in-app disclosure is shown first — **check its words against this row on the phone** | [9799150](https://support.google.com/googleplay/android-developer/answer/9799150) |
| Foreground services | Each type declared with what it does, what happens if it is delayed, a **video**, and a use case. `location`: *user-initiated location sharing*. From **27 January 2027 geofencing is no longer an accepted use** | Declare location (user-initiated sharing), microphone and camera (a call). Do **not** declare geofencing | [13392821](https://support.google.com/googleplay/android-developer/answer/13392821), [preview 16965181](https://support.google.com/googleplay/android-developer/answer/16965181) |
| Full-screen intent | On by default only for calling and alarm apps; declare it | Incoming calls only | [13392821](https://support.google.com/googleplay/android-developer/answer/13392821) |
| Account deletion | A way in the app **and** a web link that works without the app; say what is kept | In app, and `/account-deletion`. Backups are now named there (deploy with the retention rule) | [13327111](https://support.google.com/googleplay/android-developer/answer/13327111) |
| Data safety | Required for closed, open and production tracks (not for internal testing only) | Draft answers in `docs/privacy/play-data-safety.md` | [10787469](https://support.google.com/googleplay/android-developer/answer/10787469) |
| Contacts | From 27 January 2027 broad contacts access is restricted | Never requested | [16558241](https://support.google.com/googleplay/android-developer/answer/16558241) |
| Privacy policy | Active URL, not a PDF, not editable, covering location, in the app and on the listing | `https://cirava.tail95a261.ts.net/privacy`, linked in Privacy & data | [9799150](https://support.google.com/googleplay/android-developer/answer/9799150) |

## Draft: precise-location declaration

> **Which features need precise location?** Live tracking: Cirava's main purpose is letting a person share where they
> are, continuously and only while they choose, with people they pick in a private circle. Sharing is started by the
> person, runs in a foreground service with a Stop action in its notification, has an expiry, and shows the viewers how
> old the position is. Navigation: turn-by-turn guidance to a place they chose.
>
> **Why is coarse location or the location button not enough?** A circle checking that someone has arrived, or finding
> each other, needs the street, not a 2-kilometre area; and sharing continues while the person moves with the screen
> off, so a single position from a button press would be out of date within minutes. People who want less share
> approximately: Cirava offers it and works with it. (Revised 2026-11-28, docs/adr/0054: Cirava now asks for
> background location, only for continuous sharing the person turned on, so it can restart after a reboot.)

## Draft: foreground services

| Type | Functionality | If delayed or interrupted | Video |
|---|---|---|---|
| location | Continuous location sharing the person turns on | The people they chose see an old position and may believe they are somewhere they have left | Location → choose person → Share → allow → notification → leave the app → Stop |
| microphone, camera | A voice or video call in progress | The other person stops hearing or seeing them | Open a conversation → call → answer on the other phone → screen off → hang up |

## Draft: full-screen intent

> Calling. Cirava places and receives voice and video calls between two people in a circle; an incoming call is shown
> over the lock screen.

## What the listing must not say

Emergency services (Cirava does not contact them and says so); crash detection (none); guaranteed tracking or delivery
(Android and the network decide); end-to-end encrypted messages (they are not; call media is encrypted between the two
phones); texts to people without Cirava (no SMS provider is set up).

## Draft: background location declaration (added 2026-11-28, docs/adr/0054)

Not submitted: the owner submits it in Play Console → App content → Sensitive app permissions → Location permissions.
Play evaluates **one** feature; this is it.

> **Feature:** continuous location sharing with the people a person chose in their private circles (family safety).
> After the person turns it on, Cirava keeps sharing their location with those people even when the app is closed or
> not in use, and resumes it after the phone restarts, until they pause it. A notification with a Stop button is shown
> the whole time.
>
> **Why background location is needed:** the people they chose rely on seeing that they are on their way or have
> arrived. Without it, sharing stops whenever the phone restarts or Android closes Cirava, without the person
> noticing, and their circle sees an old position.
>
> **Prominent disclosure:** before any permission prompt, Cirava shows its own dialog: "Cirava collects your location
> and shares it with the people you choose in your circles, even when the app is closed or not in use, and again after
> your phone restarts, until you pause it…", with **Agree** and **Cancel**. Declining keeps Cirava usable.

**Video (30 s or less), to record on a phone:** You → Your location → *Turn on sharing* → the disclosure → Agree →
Android's location prompt → Cirava's *Background permission required* card → Android's settings page → *Allow all the
time* → back in Cirava, sharing live → close the app → the notification with Stop → another phone sees the position.
