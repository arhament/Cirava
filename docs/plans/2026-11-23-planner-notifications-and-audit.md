# Planner notifications, time picker, navigation, announcements, and a feature audit (2026-11-23)

Branch `claude/cool-kilby-ba0feb`, based on 02512cc. This is what was found, what was fixed, and
what was left, with the reason for each.

## How it was checked, and what was not

- `./gradlew :app:compileDebugKotlin :app:testDebugUnitTest`: from the JUnit XML, 514 tests, 0 failures,
  0 errors, 0 skipped. Of those, 21 are new: `PlannerNotifierTest` 8, `GatheringScheduleTest` 6,
  `AnnouncementRulesTest` 4, `BirthdayInputTest` 3. `NotificationContractsTest` also gained round trips
  for the planner targets.
- `:shared:test`: 443 tests, 0 failures, 0 skipped. `:app:compileDebugAndroidTestKotlin` passes.
- `:backend:test` (Docker, Testcontainers): 407 tests, 0 failures, 0 skipped; `PushFlowTest` 13 of them, 5 new planner cases.
- `node infra/local/string-audit.mjs --check`: 0 literals outside the allow-list.
- **Not done:** no install on the phone, and the instrumented suites were not run. That includes the
  updated `GatheringCreationTest`, which drives the new clock's AM/PM selector and depends on an English
  locale. The "end-to-end audit" was a code walk through every feature's screens, navigation and view
  models, not a hands-on session on a device. FCM delivery to a real phone was not observed.

## 1. Gathering notifications (root cause and fix)

Creating a gathering sent only a realtime socket frame. No outbox event was written, so no push went
out. Nothing in the app ever produced `EventKind.GatheringInvited` (or its planner siblings), even
though templates, channels and tap targets for them existed. Only a phone with Cirava open at that
moment refreshed, and even that phone showed no notification.

- Backend: `PlannerService` now appends an outbox event (aggregate `Planner`) in the same
  transaction as each change. Gathering created: everyone it is visible to except the host. Invited
  later: only the newly invited. Edited, called off (once only), reminder due (attendees and host),
  announcement posted (everyone but the author). Retries, such as the same device id or the offline
  queue replaying, notify nobody again. `PushFanOut` turns these into five new identifier-only
  wake-up targets (`PushKeys.PLANNER_TARGETS`) and drops anyone no longer an active member.
- App: `PlannerNotificationSync`/`PlannerNotifier` reads the gathering (or the circle's
  announcements) over the authorised routes and hands one `CiravaEvent` to `NotificationService`.
  It also catches up on every foreground and on realtime planner frames, because HyperOS drops data
  messages for apps without Autostart. A persisted set of identifiers stops the three paths from
  repeating each other.
- Notification settings gained the missing **Plans** switch: `plannerEnabled` existed but had no
  control.

## 2. Time picker

The create-gathering screen's ±30-minute steppers are replaced with Material's clock
(`CiravaTimePickerDialog`). It follows the phone's 12/24-hour setting, has an explicit AM/PM
selector, and offers keyboard entry. The date also opens a calendar that refuses past days. A start
time that has already passed is blocked with a reason. The default is this evening, or tomorrow
evening once this evening is close. Quiet hours (±1h buttons, 24-hour only) use the same picker.

## 3. Navigation

| Found | Fix |
|---|---|
| An invitation link that opened the app was handled only by the Circles tab, but the app opens on the Map tab, so nothing happened | Handled at the host, whatever is on screen |
| A check-in started from the Map tab popped back to a Safety screen that wasn't on the stack, so it stayed on the finished form | `backToTab` pops, then switches tab |
| The back arrow on a safety alert or conversation opened from a notification pushed the list on top, which looped | Same `backToTab` |
| Leaving a conversation opened from a notification left the person on its settings screen | Pops the conversation, then opens Messages |
| Venue picking: backing out of the map left the draft in picking mode, so a later unrelated long-press became a venue and popped the Map tab's root | Picking stops when the picker resumes, and only a map opened by the picker answers |
| "Open map" from Places, search, safety alert, assistant and gathering navigation stacked a second map instance | Switches to the Map tab |
| Driving's "open safety" pushed the Safety tab root as a sub-screen | Switches tab |
| A notification target whose route the build lacks would throw | Shows "unavailable" |
| A gathering's cancel button was shown only to the host, though the owner and admins may also cancel | Shown to the host, owner and admins |

## 4. Announcements

Before: post and list only. The text box was cleared before the server answered, so a refused
notice was lost. Post accepted a tap with no circle. An expired notice stayed on screen. The author
and the end time weren't shown. One tap took a notice down for everyone. Nobody was notified.

Now: the post result comes back from the view model, and the text is cleared only once the notice is
sent or queued. Post is disabled when it can't work. There is a length counter and a
"Posting…" state. Notices expire on screen (the screen's clock ticks). Each notice shows "Posted by …"
and "Shown until …". Taking one down asks first, and the permission rule mirrors the server's. Every
member is notified, and the tap opens that circle's announcements (new `OpenAnnouncements` target).
Empty, loading, error and unavailable states come from the planner frame.

## 5. The rest of the audit

- **Planner errors were silent outside Today.** A refused task, item or birthday on its own screen
  showed nothing. `PlannerFrame` now shows unavailable, no circle, loading, a dismissible message, and
  a load problem with Try again, for every planner screen.
- **Offline looked like an empty planner.** Every read fell back to an empty list. Reads now keep
  the circle's last answer and say the read failed. Today no longer claims "Nothing planned today"
  while loading or after a failed read. Switching circles no longer shows the previous circle's data.
- Today: removed a second row of circle chips whose taps did nothing. The "N things to buy" chip did
  nothing and now opens Shopping, and announcements open Announcements.
- Every planner screen now refreshes when opened (only Today did).
- Birthdays: an impossible date (31/2, 29/2 in 2023, a future year) was sent anyway and the form was
  cleared. It is now checked first, with the reason shown, and the fields use a number keyboard.
- Confirmation added for calling off a gathering (which tells the whole circle), deleting a saved
  place, and deleting an automation. Each was a single tap.
- Calls: a refused microphone permission ended in silence. It now shows the reason.
- Trip watch "until" time used a fixed `HH:mm`; it now uses the locale's format.

## Left, with reasons

- `AssistantCopy` still formats times as `HH:mm`. `AssistantViewModelTest` pins that format, and the
  locale-dependent alternative would make the test depend on the machine. Changing it is a product
  decision, not a fix.
- No push or notification for `TaskAssigned`. The app has no way to assign a task, so there's nothing
  to produce it.
- Removing a task, shopping item or birthday still has no confirmation. These are small, quick to
  re-add, and the same as before.
- Planner screens other than announcements still clear their input before the server answers (tasks,
  lists, items). Writes that can't leave the device are queued, so typed input is not lost offline.
  It is lost only on a server refusal.
- Notification taps that target a tab root (Safety) still push it rather than switching tabs.
  Harmless, and changing it means reordering the host's effects.
- Notification text still names no gathering title. That is by design (ADR 0044: lock-screen safe).

## Follow-up the same day: form state, dates, directions

**Gathering form reset after choosing a venue.** The form kept its fields in plain `remember`, which
is discarded when the venue picker opens. `chooseVenue` also replaced the whole draft with
`GatheringDraft(venue = venue)`. The name went blank and the date fell back to today. The form now
lives in the view model's `GatheringDraft` (title, date, time, all-day, invitations), and choosing or
removing a venue touches only the venue (`withVenue` / `withoutVenue`). Saving now waits for the
server: the form closes only once the gathering exists, and a refusal keeps everything typed and
says why. Before, it cleared and closed on tap.

**Future gathering showing on today.** The same reset was the cause: the date silently fell back to
today, so the gathering really was created for today. The rest of the path was checked and is
correct. Screen arithmetic, the request body, the server's window query and occurrence expansion, and
the calendar's day grouping are now pinned by `GatheringDateRoundTripTest`, which runs the real
gateway against a scripted server. After creating, the calendar opens on the gathering's own day and
month. Before, a gathering next month was simply out of view.

**"Route here" / "Navigate" did nothing.** Production has no `CIRAVA_ROUTES_API_KEY` (Google Routes is
paid), and the server log shows every `POST /v1/routes:plan` answering 503. These actions now hand the
destination to the phone's maps app (`ExternalDirections`). It tries Google Maps' own
`google.navigation:` first, then any `geo:` app, then the browser. That gives live, rerouting
turn-by-turn from the current GPS position. The maps app asks for its own location permission, so
Cirava needs none for this, and nothing about the person leaves the phone.
- **Map marker card:** "Route here" opens directions. "Share a trip" (Cirava's own trip, with an ETA
  the circle can follow) stays where routing is configured. The trip view model learns the server's
  "not configured" answer and stops offering it for the session.
- **Gathering "Navigate"** opens directions to the venue.
- **Saved place details** gain "Directions".
- **Trips:** the trip card and navigation screen offer "Directions" wherever Cirava's in-app guidance
  cannot start.

**Other sub-screen and map flows.**
- The same trap as the venue picker existed for "Move on map". Backing out left the place in move
  mode, so a later long-press anywhere moved it and popped the Map tab's root. Moving now ends when
  the place screen returns or when the map wasn't opened for a move.
- Typed text in Birthdays, Shopping, Tasks and the check-in label/note now survives rotation and the
  app being reclaimed in the background (`rememberSaveable`).
- The venue picker, place create/rename and announcements already kept their input.
- There is no edit-gathering screen to check.

Still left: Cirava's own trip and route watch need a Routes key on the server (a paid Google
service). Without it they are not offered, and directions go through the maps app instead.

## Tested on the phone (release build), 2026-11-23 evening

Driven over adb on the owner's Xiaomi. The only member of "Family" is the owner, so the test gatherings
notified nobody else. Both test gatherings were called off.

**Worked:**
- The form kept its name, date, time and venue through the saved-place picker, through picking on the
  map, and through a rotation.
- Past days are disabled in the date picker, and the clock shows an explicit a.m./p.m. selector.
- After saving, the calendar opened on the gathering's day.
- Navigate opened Google Maps in turn-by-turn navigation from the current position.
- Call this off asked first, then showed "Called off".

**Found and fixed:**
- **Times were stored and shown in UTC.** The planner took its zone from the app's `Clock`, which is
  `Clock.systemUTC()`, so 8:30 pm read "15:30, times shown in Z" (51436d3). Correction to the first
  write-up and that commit message: Pakistan is UTC+5, so the wrong day boundary affected only
  gatherings between midnight and 5 am. It did not move evening gatherings to "today". The "future date
  shows as today" report came from the form losing its date (9682a3f).
- A host was told "You're not invited to this one" on the gathering screen (51436d3), and "Not invited"
  on Today (this commit).
- Planner times ignored the phone's 12-hour setting ("20:30" next to a picker saying "8:30 pm"). They
  now follow it (`PhoneClock`, set when the activity starts).
- In landscape the calendar did not scroll, so the day's gatherings under the grid were unreachable.
  The screen now scrolls as one column.

**Left:** gatherings created before 51436d3 keep their stored UTC zone and still say "times shown in Z".
Calling a gathering off takes a few seconds over the network, and the screen shows nothing while it
waits.

## Whole-app pass on the phone (release 5a597e3), 2026-11-23 night

Tested by driving the app over adb. Nothing was sent to anybody: the owner is the only member of the one
circle. **Corrected 2026-11-24:** this said every test object was removed afterwards, which is not true. The
invitation link was revoked, the check-in cancelled, and the birthday and announcement removed; but the task
"Test task - ignore" was only ticked, not deleted, and the called-off test gatherings ("Cirava test dinner",
"Zone check", "Clock check") and ended check-ins stay on the server until their retention passes.

**Worked:**
- **Map:** switching scope between Everyone and Family, place markers, "Show my location" (live, precise)
  and Hide, "Save here as a place" (form, then cancel).
- **Places:** the list, place details with Directions, delete confirmation, and the move-on-map fix
  (backing out, then a long press offers a new place and does not move the old one).
- **Circles:** circle details and permissions, the assistant's "not set up" state, invitation links
  (create and revoke), and the Join screen rejecting a bad link.
- **Planner:** tasks (add, tick, remove), birthdays (the invalid-date check, add, remove), plus
  gatherings and announcements as tested earlier.
- **Safety:** home, check-in start and cancel, settings, and emergency contacts (the add form stays
  disabled while empty).
- **Messages:** the empty state and the New screen.

**Found and fixed (this commit):**
1. "Share a trip" did nothing visible without a location fix: its message was shown only beside a trip.
2. Tasks, shopping lists and items could be added only with the keyboard's Done key. Each field now has
   an Add button.
3. A ticked task vanished at once, with no way to undo. It now stays under "Done just now" for the session.
4. "Year (optional)" wrapped onto two lines and made that box taller than Day and Month. It now has the
   label "Year" with the hint "Optional".
5. A birthday was removed on one tap of the bin beside the name. It now asks first.
6. Safety, driving, messages, circles, the map, guidance and sign-in showed 24-hour times ("21:05") on a
   12-hour phone. Every short time now follows the phone's setting.

**Not tested, on purpose:**
- **Ask for help:** it would alert emergency contacts. The tool sandbox also refused to open even its
  dialog; the code shows a confirmation comes first.
- **Calls, and sending messages:** they would reach other people, and the owner's only circle has
  nobody else in it.
- **Shopping lists:** there is no way to delete or rename one, so a test list would stay in the owner's
  account for good. That missing delete is itself a gap, left for a follow-up.
- **The You tab** (location, notifications, account, driving, automations, privacy, membership): the
  owner started using the phone partway through, so driving it stopped.

### The You tab and Messages settings (continued the same night)

**Worked:**
- **Your location:** Start and Stop collecting.
- **Notifications:** the new Plans switch (off, then back on); quiet hours with the a.m./p.m. picker
  (turned on, then back off).
- **Account & security:** sessions, devices, passkeys and security history.
- **Driving:** start and end, and settings.
- **Automations:** a test rule ("When I stop driving, remind me", just me) was created, its history
  read, switched off and on, and deleted after confirming.
- **Membership and Privacy & data:** both read well, and the privacy policy link opens (200).

**Found and fixed (this commit):**
7. Messaging settings said messages and read receipts would sync "once messaging sync is available".
   The server already syncs them. The settings now say so when connected, as the conversation list did.
8. Driving settings said "no remote delivery yet". The phone publishes driving presence to the server,
   so the chosen circle's phones do see it. The copy now says that when connected.
9. Automations: an automation's on/off switch had no label for TalkBack, and its preset times read
   "8:00" and "18:00" on a 12-hour phone. Both are fixed.
10. Account and location times were 24-hour with seconds ("21:14:15"); they now follow the phone's clock.

**For the owner, not changed by me:**
- Android's notification permission for Cirava read **off** that night ("Notifications are off for this
  phone"). **Corrected 2026-11-24:** the system now reports it granted (`POST_NOTIFICATIONS: granted=true`),
  so it is no longer what stands between the phone and a notification; HyperOS Autostart is denied and the app
  sits in the RARE standby bucket, which can delay or stop one while Cirava is closed.
- Two older sessions for this same phone (22 Nov) are still signed in. The owner may want to sign them
  out from Account & security.

**Gap noted:** the automation builder offers only fixed times ("every day at 8:00", "after 18:00"), with
no way to choose a time. It needs the same time picker the planner has: a follow-up.
