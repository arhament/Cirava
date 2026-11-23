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
