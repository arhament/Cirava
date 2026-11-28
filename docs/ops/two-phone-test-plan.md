# Two-phone test plan (2026-11-24, ready to run 2026-11-26, phone B named 2026-11-28)

Nothing between two people on two phones has ever been tested. A scripted second person has (launch checklist,
section I), and it does not fill in a single row below. This is the plan; results go in the last column from what was
seen, never from what should have happened.

## What is needed

| | Phone A | Phone B |
|---|---|---|
| Phone | The owner's Xiaomi 24117RN76G (HyperOS 3, serial `cepjfe5dz9baorjn`) | The Infinix X6885 (XOS, Android 16, serial `1479770592000057`) |
| Account | The owner's, or a fresh test address | A second email address you can read (a Gmail `name+cirava@gmail.com` works) |
| App | The release candidate | The same release candidate, installed from the same APK or the Play internal track |
| Person | You | Somebody who has agreed to be part of a test and knows alerts will be test alerts |

- Make a circle called **Test** for this. Never ask for help or miss a check-in in a circle with people who do not know.
- Both phones: allow notifications when Cirava asks. On the Xiaomi also decide about Autostart (below).
- Write the time of every step. A delay is a result.
- While testing, I can read the server log for what was sent: `push.fanout type=… tokens=… failed=…`.

## When it counts as passed

The two-phone test is passed only when **two separate physical phones, each signed in to its own real account, held
by two people**, have gone through sections A to H and every row has a result written from what was seen. Rows run
by one person holding both phones, by a scripted second account (launch checklist I) or by instrumented tests do not
count, however they turn out. A row that fails is written down as failed, with its time and the server's log; it is
not re-run until it passes and then recorded as passed.

The Xiaomi keeps its own account and data throughout: nothing on it is reinstalled, cleared or signed out. Only the
Infinix is prepared.

## Phone B: the Infinix

- **Clean first.** `bash infra/local/two-phone-day.sh clean 1479770592000057` lists Cirava debug or test packages
  on it (it had the debug app and test app for the instrumented run, removed afterwards on 26 Nov). With `REMOVE=1`
  it removes them; the Infinix has no Cirava data anybody needs.
- **Install** the same release APK as on the Xiaomi, on the Infinix only:
  `bash infra/local/two-phone-day.sh install <release apk> 1479770592000057`.
- **Sign-in** is the second person's: their own email address, their own code. Nobody types it for them.
- **XOS power manager.** The Infinix freezes apps in the background (its log says `Usf_Hiber` … `freeze uid`);
  this is what stopped three instrumented tests from finishing in time (launch checklist J). Run sections B3 and H
  once as the phone comes, and, only if its owner agrees, once with Cirava allowed to run in the background in its
  settings (*Settings → Apps → Cirava → Battery*, wording varies). Record both.
- **The launcher's "clean" swipe** (swiping up on the recent-apps screen) stops Cirava like *Force stop*: sharing
  stops until it is opened again. Note whether the person uses it.

## Coverage asked for (28 Nov), and where each is

| Area | Rows |
|---|---|
| Invitations and membership | A1–A7, E12 |
| Location sharing and revocation | B1–B8 (B5 is revocation; A5 removal ends access) |
| Messaging | C1–C7 |
| Planner | D1–D13 |
| Safety notifications | E1–E12, only in **Test**, both people knowing; no real emergency service is ever involved |
| Driving | F1–F4 |
| Calls | G1–G8 |
| Every notification kind in every state | H |

## On the day, in order

Both phones on USB or wireless adb to this PC. Every command is in `infra/local/two-phone-day.sh`; none changes a
phone setting, uninstalls anything or reads anybody's messages.

1. `bash infra/local/two-phone-day.sh check`: both phones listed, Cirava's version, notifications allowed, standby
   bucket, battery exemption, whether on power. A phone on power does not doze: unplug for section H.
2. `bash infra/local/two-phone-day.sh install <the candidate's release APK> 1479770592000057` puts it on the Infinix;
   a debug or test build is refused. The Xiaomi already has the candidate; if a newer one is to go on it, `install -r`
   updates it in place and keeps its data, and only with the owner's say-so. (On this Xiaomi `adb install` hangs:
   its file channel is broken; `bash infra/local/install-debug.sh cepjfe5dz9baorjn <release apk>` copies through the shell
   channel instead and also updates in place.)
3. Before each section: `bash infra/local/two-phone-day.sh mark "B3 start"`. The log's times are what delays are
   measured against.
4. After each section: `bash infra/local/two-phone-day.sh server 15` saves the server's view of the last 15 minutes
   (what was sent, to how many phones, any refusal or error) beside the marks.
5. Anything odd: `bash infra/local/two-phone-day.sh shots "<what>"` and `... tray` (channel and time only).
6. Safety rows (E): say out loud to the other person before each one. Only in the circle **Test**, only with the two
   of you in it.

Expected, from the scripted run and the locked-phone test (launch checklist I; `xiaomi-notifications.md`): changes in
a circle reach an open app within about 5 seconds without a push; a push reached a locked, dozing Xiaomi in 4.7 s.
A result much slower than that is worth writing down even if it "works".

**On the Xiaomi, for notifications while Cirava is closed** (your choice; Cirava works without it, less promptly):
Settings → Apps → Manage apps → Cirava → **Autostart** on; same page → **Battery saver** → **No restrictions**;
Notifications → on, and for *Safety* allow lock screen and floating notifications. Without Autostart HyperOS may hold
or drop messages for an app that is not running. Run section H both ways and record the difference.

## A. Accounts and circles

| # | Do | Pass when | Result |
|---|---|---|---|
| A1 | B installs, signs in by email code | Code arrives within a minute; B is in | |
| A2 | A creates **Test** and invites B by link | B opens the link, joins; A is told; both see two members | |
| A3 | A renames the circle | B sees the new name within a minute or on opening | |
| A4 | A makes B an admin, then a member again | B's role changes and B is told | |
| A5 | B leaves; A invites again; A removes B | Each is told; after removal B's app shows none of the circle's plans, messages, places or people | |
| A6 | A third account (not invited) opens B's old link | Refused | |
| A7 | B adds a passkey, signs out, signs in with it | No email code needed | |

## B. Location sharing

| # | Do | Pass when | Result |
|---|---|---|---|
| B1 | A shares with B for an hour, precise | B is told; B's map shows A with "live" or an honest age | |
| B2 | A switches to approximate | B's marker becomes an area, not a point | |
| B3 | A walks 10 minutes, phone locked, app swiped away, continuous on | B's marker moves; the age is honest when it pauses | |
| B4 | A turns mobile data off 3 minutes, then on | B sees the age grow, never a false "live"; then it recovers | |
| B5 | A stops sharing | B's marker goes at once and stays gone after B restarts the app | |
| B6 | B never shares | A sees nothing of B, and B's screen says so | |
| B7 | After B views A | A's privacy export lists the view | |
| B8 | Battery: A shares continuously for 2 hours, screen off | Note battery % before and after on A | |

## C. Messaging

| # | Do | Pass when | Result |
|---|---|---|---|
| C1 | A and B send ten messages each | Once each, in order, sent/delivered/read true on the other phone | |
| C2 | B in flight mode; A sends three; B reconnects | All three arrive once, in order | |
| C3 | A in flight mode sends two; kills the app; reconnects | Both leave by themselves after opening; never shown as sent before | |
| C4 | Edit, delete for everyone, react | B sees each | |
| C5 | B mutes the conversation; A sends | No notification on B; message is there | |
| C6 | Lock screen of B when A sends | Says a message arrived; no words, no sender | |
| C7 | A direct conversation A→B | Nobody else in the circle sees it | |

## D. Family planner

| # | Do | Pass when | Result |
|---|---|---|---|
| D1 | A plans a gathering tomorrow at a venue, inviting B | B is notified; opens it from the notification; time reads right on B's 12/24-hour setting | |
| D2 | B answers Going; then Maybe | A sees each | |
| D3 | A edits the time and venue | B is notified once; sees the new time | |
| D4 | B and A edit at once (A has the form open while B, as admin, changes it) | The second save is refused with "somebody else changed this" | |
| D5 | A gathering 70 minutes ahead | Both get the reminder about an hour before | |
| D6 | A calls it off | B is notified; detail says cancelled; no Edit button | |
| D7 | A posts an announcement | B notified; opens the circle's announcements | |
| D8 | A gives B a task; B ticks it | B notified once; A sees it done | |
| D9 | Two phones tick the same shopping item | Got once | |
| D10 | B renames, then deletes a list | A sees it; the delete asks first and says how many items go | |
| D11 | Each of the above with the other phone offline | Nothing says saved that is not; queued changes say waiting and then go | |
| D12 | B hosts a gathering; A, as the circle's owner, opens it | A sees *Call this off* and no *Edit* (only a host edits); calling it off reaches B live | |
| D13 | A writes a task; B ticks it while A has Tasks open | A sees it ticked within a few seconds, without leaving the screen | |

## E. Safety — only in **Test**, with both people knowing

| # | Do | Pass when | Result |
|---|---|---|---|
| E1 | A starts a 15-minute check-in, confirms in time | B told it started and ended well; no alert | |
| E2 | A starts one and does not confirm, phone locked | A is told first; B gets an urgent alert; note seconds after the deadline | |
| E3 | A asks for help | B's phone sounds on the Safety channel, through quiet hours; B acknowledges; A sees it | |
| E4 | A resolves | B told; alert closed on both | |
| E5 | B (not in A's circle) is A's emergency contact | B gets a notification asking; accepts; E3 again reaches B as a contact | |
| E6 | A starts a check-in, goes offline, cancels offline, stays offline past the deadline | Record exactly what B sees. The cancel cannot reach the server; an alert is the safe answer | |
| E7 | As E6 but back online before the deadline, app closed | No alert | |
| E8 | As E6, restart A before reconnecting; do not open Cirava | On HyperOS without Autostart the cancel waits until Cirava is opened. Record | |
| E9 | B has Cirava open on any screen; A asks for help | A red line on B within about 5 s, named ("A in Test asked for help"); the lock screen of B names nobody | |
| E10 | B is both in Test and A's emergency contact; A asks for help | B hears **once** (one tray notification, one red line) | |
| E11 | B is A's contact and has left Test; A asks for help, then resolves | B is told as a contact, then "Someone who listed you is okay"; the red line goes | |
| E12 | B joins Test by link while A has the circle open | A sees B by name, "Awaiting confirmation", within about 5 s; confirming shows B's name everywhere at once | |

## F. Driving and automations

| # | Do | Pass when | Result |
|---|---|---|---|
| F1 | A (passenger) shares driving with the circle and starts driving mode | B told; driving shown; no speed or place | |
| F2 | An automation "every day at (3 minutes from now), remind me" on A | A notified within about 8 minutes; history says it ran | |
| F3 | "When I get to (a saved place), tell my circle" | B notified; the text names no place | |
| F4 | Directions to a venue | The phone's maps app opens on it | |

## G. Calls

Camera and microphone permission are asked when the first call is placed or answered.

| # | Networks | Pass when | Result |
|---|---|---|---|
| G1 | Both on the same Wi-Fi | Rings within 5 s; two-way sound | |
| G2 | A on Wi-Fi, B on mobile data | Connects; say whether direct or relayed (the server's TURN log shows an allocation) | |
| G3 | Both on mobile data, different operators | Connects through the relay | |
| G4 | B locked, app closed | Rings over the lock screen; answer works | |
| G5 | Video, both directions; camera off/on; speaker | Works | |
| G6 | Decline, no answer, caller hangs up while ringing | Each phone says what happened; nothing keeps ringing | |
| G7 | Mid-call, B switches Wi-Fi → mobile data | Record: recovers, or ends and says so | |
| G8 | A calls while B is in another call | Says busy | |

## H. Notifications, in every state

Send each kind from A to B in each state and write the delay in seconds, or "not shown".

| Kind | B open | B in background | B swiped away | B locked 10 min | B after restart, not opened |
|---|---|---|---|---|---|
| Circle invitation | | | | | |
| Member joined / left | | | | | |
| Location shared / stopped | | | | | |
| Check-in started / missed | | | | | |
| Help request | | | | | |
| Emergency-contact request / alert | | | | | |
| Message | | | | | |
| Gathering invitation / change / called off / reminder | | | | | |
| Announcement | | | | | |
| Task given | | | | | |
| Automation reminder | | | | | |
| Incoming call | | | | | |
| Signed out from another phone | | | | | |

Then the same for *help request* and *message* on: Wi-Fi; mobile data; the Xiaomi with Autostart off, then on.
Check each lock screen names no person, circle, place or message, and that tapping a notification for something B has
since lost access to says it is unavailable.

A notification that never arrives on a closed Xiaomi with Autostart off is the phone's policy, not necessarily a
fault in Cirava; the same test on phone B is the control.
