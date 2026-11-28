# ADR 0054 — Persistent, opt-in location sharing and automatic recovery

Status: accepted 2026-11-28 (owner's request of that day). Revises ADR 0010 and ADR 0040 on one point: Cirava now
asks for `ACCESS_BACKGROUND_LOCATION`, only for continuous sharing the person turned on, after a prominent disclosure.

## Audit (2026-11-28, before any change)

| Piece | What exists | Gap against the request |
|---|---|---|
| Sharing switches | `PrefsLocationSharingSettings`: `enabled`, `precision`, `continuous` in one SharedPreferences file for the whole phone | A boolean cannot tell *never decided* from *deliberately off*. The file is **reset to off at every sign-out**, so a person who signs out and back in has to turn sharing on again |
| Default | Off; publishing "never starts because the app launched" (ADR 0038 §10). Deliberate privacy decision, kept: nobody shares before choosing to | — |
| Publishing loop | `LocationCloudService.publishingLoop`: needs a session, the switch, at least one live grant held by the server; continuous mode through the foreground service, else only while the app is in front | Grants are read from the server **only while the app is in front**, so a process started in the background cannot know it may publish |
| Continuous sharing | `ContinuousSharingService` (type `location`), started only while the app is visible (`ContinuousSharingController` refuses otherwise); `START_NOT_STICKY` | Killed by Android: not restarted. After a reboot: nothing until the app is opened |
| Background permission | `ACCESS_BACKGROUND_LOCATION` removed from the merged manifest on purpose (ADR 0010/0040; `release-manifest-audit.mjs` fails if present) | Without it Android does not let a location service **created in the background** (boot, process restart) read location. Boot is not one of the exemptions; a tap on a notification is |
| Boot | `RECEIVE_BOOT_COMPLETED` only for the persisted safety job | No location recovery |
| WorkManager | Not used for location | — (none added) |
| Disclosure | A dialog before *Keep sharing when the app is closed*, in Play's terms | Nothing asks a new person to decide; nothing explains the background permission or links to its settings page |
| Status | `LocationPublicationState` lines on the Your location screen and the map sheet; the server's accepted time is the "last sent" | The header chip on Your location follows an old local list (`viewers`) and said **Not sharing while sharing** (two-phone run, 28 Nov). Paused and never-decided read the same |
| Server | Grants per person per circle, ended on leave/removal, checked on every read; a stop deletes the stored point | No change needed: who may see is still decided only there |

Two-phone findings that bear on this (`docs/ops/two-phone-results-2026-11-28.md`): the stale chip; a stationary phone
uploads every 5–10 minutes, so a viewer waits that long after a change. Unmerged work: the join-link fix touches
only the circles screens and navigation, no conflict.

## Decision

**One persisted decision per account**, on the phone, in the existing settings store (no second store):

| Decision | Meaning | Set by |
|---|---|---|
| `NotConfigured` | Never chosen on this phone for this account. Nothing is published. A choice card is shown | Default; a new account |
| `Enabled` | Opted in. Publishing runs whenever the server holds a grant and Android allows location | The person: *Turn on* (card or switch), or sharing with someone |
| `Paused` | Deliberately off (paused, declined, or *Stop* in the notification). Never restarted except by the person | The person |

Derived, never stored: **permission unavailable** (Enabled, but Android has withdrawn location), **background
permission required** (continuous sharing on, "Allow all the time" not given: sharing continues while the
notification shows, but cannot restart by itself after a restart), **waiting for a fix**, **sharing live**.
The decision is kept per account and survives sign-out, app restarts, process death and reboots. A different account
on the same phone starts at `NotConfigured`. Deleting the account deletes its decision.

Existing installs: the old phone-wide switch moves to the first account signed in after the update: on → `Enabled`
(with its continuous and precision choices); off → `Paused` (it was off; nobody is switched on by an update);
never written → `NotConfigured`.

**Recovery**, in the existing pieces only:

- The publishing loop also reads grants when the app is not in front but the decision is `Enabled` (once on start,
  then every 15 minutes), so a background start can decide.
- `ContinuousSharingController` may start the service from the background **only when Android allows it**:
  `ACCESS_BACKGROUND_LOCATION` granted. Otherwise it does not try.
- After a reboot or an app update, a receiver wakes the app; the loop does the rest. Without the background
  permission it posts one quiet notification, *Tap to resume sharing*; the tap starts the service (Android's
  notification exemption). Nothing is shared until then.
- The service becomes `START_STICKY`. A restart by Android with no intent re-enters foreground only if the decision is
  still `Enabled`, continuous is on and the background permission is held; otherwise it stops itself.
- One service, one engine demand, one publishing loop: the controller ignores a second start; no worker is added;
  no grant is ever created by recovery.

**Permission flow** (Android's supported order): disclosure (Cirava's own dialog, before any system prompt) →
foreground location → a second explanation naming the setting by Android's own label
(`getBackgroundPermissionOptionLabel`) → the system's background request, which on Android 11+ opens the settings
page. Declining either keeps Cirava usable; the decision stays as chosen and the status says what is missing.

**Revocation of a permission** never changes the decision. Publishing stops (Android also kills the process) and the
status says *permission required*. If the person grants it again they have re-allowed it themselves; sharing then
resumes because they never paused it.

## Consequences

- Google Play: background location now needs the **Permissions declaration form** and a short video (disclosure,
  prompt, the feature working in the background) before release. The disclosure text, the store listing and the
  privacy policy must say so. This is a release blocker until the owner submits it; nothing here claims approval.
- `release-manifest-audit.mjs` now expects `ACCESS_BACKGROUND_LOCATION` (and still fails on storage permissions).
- Manufacturer power managers (XOS `Usf_Hiber`, HyperOS without Autostart) may still freeze or stop Cirava; that is
  measured on the two phones, not promised away.
