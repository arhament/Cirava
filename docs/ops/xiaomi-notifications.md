# Notifications on the Xiaomi (HyperOS), as measured (2026-11-26)

The owner's Redmi (24117RN76G), HyperOS 3.0.305.0, Android 16, Cirava 1.0 (4), production server, Wi-Fi. Each
time was read from the phone's own logs and the server's, not estimated.

## Results

| Phone state | Server sent | Phone received | Shown | Notes |
|---|---|---|---|---|
| Cirava in the background, screen on (24 Nov) | 3:41:38.8 | 3:41:39.2 | 3:41:43.2 | Autostart off |
| Cirava's process killed (`am kill`, 24 Nov) | 3:51:38.9 | 3:51:39.2 (process started by it) | 3:51:42.8 | Autostart off |
| **Locked, screen off 18.6 minutes, deep Doze forced, on battery as far as Android knew (26 Nov)** | 10:19:13.45 UTC | 10:19:13.74 | 10:19:18.17 | Cirava was *frozen* by HyperOS ("UidFrozen"); Google's high-priority message unfroze it |

How the locked test was made: a personal reminder on the owner's own account ("every day at 3:15 pm, remind me",
deleted afterwards), the screen off, then `dumpsys battery unplug` and `dumpsys deviceidle force-idle`, which put
the phone into the deepest Doze at once rather than after an hour. Both were undone afterwards
(`dumpsys deviceidle unforce`, `dumpsys battery reset`); no setting was changed.

Of the 4.7 seconds, 0.3 is Google and 4.4 is the phone: unfreezing the app, waking the network, refreshing the
session and reading the reminder from the server before showing it.

## What HyperOS does to Cirava, and what it means

- **Standby bucket 40 ("rare")** at the time of the test. Android gives an app in this bucket a small daily allowance
  of high-priority messages. Every wake-up Cirava sends that shows nothing (your own act echoed to your phone) is
  already sent at normal priority, so the allowance is kept for things that become notifications.
- **"Greeze" freezes Cirava** when it is in the background. A high-priority message unfreezes it; a normal-priority
  one may wait until the phone is next used.
- **Autostart** is off unless the owner turns it on (Settings → Apps → Manage apps → Cirava). With it off, the tests
  above still delivered. HyperOS is known to hold or drop messages for apps it has "cleaned" after a swipe from
  recents or a long time unused; that case was not reproduced here and is the reason the two-phone plan runs
  section H with Autostart off and on.
- **Battery saver** on HyperOS is not Android's (`isPowerSaveMode` stays false), so Cirava cannot tell it is on.

## Not shown by these tests

- A real hour or more without forcing Doze: forced deep idle is Android's own test method and the same state, but
  HyperOS's own cleaners also look at time.
- Mobile data instead of Wi-Fi.
- A safety alert: the reminder travels the same path (Google's high-priority message to the same receiver), but a
  safety alert was not sent, because on production it would reach real people.
- Swiped away from recents, or after a restart without opening Cirava.

These belong to section H of `two-phone-test-plan.md`, with a second person and their phone.
