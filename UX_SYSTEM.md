# Cirava — UX System

The design system behind the product promise in `PRODUCT.md`. Tokens and components
described here exist in `core/design/`; the location semantics live in
`domain/location/`.

## Design principles

1. **Honesty over comfort.** An uncertain answer, shown honestly, beats a confident
   wrong one. Cirava would rather say "18 minutes ago" than "just now".
2. **Absence of data is information.** "Stopped sharing", "offline", "never had a fix"
   and "stale" are four different facts. They must never look alike, because collapsing
   them lets Cirava imply someone is hiding when their battery died.
3. **Consent is visible.** Sharing state is never something a user has to go looking
   for.
4. **Calm by default.** Urgency is reserved for genuine urgency. Everything else waits,
   groups, or digests.
5. **Explain, then act.** Every alert says why it fired. Every permission says what it
   buys.
6. **Earned autonomy.** Interfaces should make relationships freer over time, not
   permanently controlling.
7. **Safety is one action away** from anywhere in the app.

## Information architecture

Five destinations:

**Map · Circles · Gatherings · Safety · You**

Plus a globally reachable **"Who can see me right now"** surface — current viewers,
active shares, and every countdown — because principle 3 is worthless if the answer is
three taps deep. `SharingIndicator` is the always-visible entry point to it.

## State modelling

Cirava deliberately does **not** funnel every screen through one universal sealed state
type. A single god-state forces domains to represent states that do not apply to them,
and — worse — tempts the opposite: flattening genuinely distinct states into whichever
generic bucket is closest.

The rule instead:

- **Each domain models the states that actually apply to it.** Location has availability
  and freshness; a circle invitation has pending/accepted/declined/expired; they should
  not share a type just to share a container.
- **Shared *primitives* are reusable, not mandatory.** `CiravaStateContainer`,
  `EmptyState`, `ErrorState`, `OfflineBanner`, `DegradedBanner` and `PermissionPrompt`
  are building blocks any domain may adopt.
- **`CiravaStateContainer` owns no state type.** It inspects nothing and decides
  nothing; it is layout only. The caller has already decided what to show.

### States every data surface must have an answer for

Not a type to implement — a checklist to satisfy, enforced by the Feature Approval Gate:

happy path · loading · refreshing · empty · recoverable error · permanent error ·
offline · stale · permission denied · permission revoked mid-session · degraded ·
process death · configuration change · light and dark · reduced motion · screen reader

## Location truth model

Two orthogonal axes, in `domain/location/`:

**`LocationAvailability`** — *can* we see it, and on what terms:
`Available(sample)` · `Offline(lastKnown?)` · `NotShared` · `PermissionRestricted(reason)` ·
`NeverAvailable`

**`LocationFreshness`** — how old what we have is:
`Live` · `Recent` · `Aging` · `Stale`

They are separate so combinations stay representable:

| Combination | Meaning |
|---|---|
| `Available` + `Recent` | A current position |
| `Available` + `Stale` | **We hold a position and must not present it as current** |
| `Offline(lastKnown)` + any freshness | Device unreachable; last-known shown with its age |
| `Offline(null)` | Device unreachable and nothing to show |
| `NotShared` | A person's choice. Carries no position and cannot be stale |
| `PermissionRestricted` | The OS is withholding. Actionable, and not the person's doing |
| `NeverAvailable` | No fix has ever existed for this member |

`LocationStateCombinationTest` pins this: if the axes were ever merged, those cases stop
compiling.

`LocationAccuracyMode.Approximate` (what the OS granted) and `LocationPrecision.Approximate`
(what a person chooses to share) are orthogonal again — both are choices and can be
perfectly fresh. Neither must ever render as a degradation.

### Freshness thresholds are provisional

`FreshnessPolicy.InitialDefaults` (30s / 5m / 30m) are **initial policy defaults, not
product constants.** They are defensible starting points, not measurements. The Phase 5
engine now records inter-update intervals and capture-to-receive latency
(`LocationTelemetry`, in-memory, identifier-free); once that has been read across real
conditions the thresholds are re-derived from it — not before. Thresholds are a constructor
parameter precisely so that re-deriving them is configuration, not refactoring. Do not
encode these numbers into user-facing copy or marketing as guarantees.

## Components

| Component | Job |
|---|---|
| `CiravaStateContainer` | Consistent layout for surface-filling state messages. Owns no state. |
| `EmptyState` | Nothing exists yet — always offers the action that would fill it. |
| `ErrorState` | Something failed. Retry offered only when retrying could help. |
| `OfflineBanner` | No connectivity; on-screen data is last-known and says so. |
| `DegradedBanner` | Working but impaired. Must name the cause and offer the fix. |
| `PermissionPrompt` | Explains the benefit before asking. Denial is a valid answer. |
| `SharingIndicator` | Am I sharing, with how many people, until when. |
| `FreshnessBadge` | How old a reading is — by shape *and* text. |

Banners qualify content rather than replacing it: when a location is stale, hiding the
map would be less honest than showing it with the caveat attached.

## Accessibility

- **Contrast:** WCAG AA (4.5:1) for normal text, enforced by
  `CiravaExtendedColorsContrastTest` and `ThemeContrastTest` rather than asserted in a
  comment. An earlier palette shipped a warning role at 3.79:1 while claiming
  compliance; that is why these are tests.
- **Never colour alone.** `FreshnessBadge` encodes state as shape (solid / thick ring /
  thin ring / struck-through) plus a text label. A colour-blind user reading a safety
  signal is a requirement, not a nicety.
- **Touch targets** ≥ 48dp.
- **Dynamic type** to 200% without clipping; `CiravaStateContainer` caps message width
  for readable measure.
- **Screen reader:** meaningful `contentDescription` on composite indicators;
  `FreshnessBadge` announces "Stale, updated 2 hours ago" as one node rather than
  leaking its decorative glyph.
- **Reduced motion** honoured via `rememberReducedMotionEnabled()`.
- Map surfaces need a defined TalkBack traversal order and a non-map equivalent —
  specified before the map is built. The Phase 5 location screen *is* the non-map
  equivalent: `FreshnessBadge`, `AccuracyIndicator` and the coordinate line each expose
  one merged description ("Precise, within ~20 m").

## Motion

Motion explains state change and spatial relationship. It is never decoration and never
delays comprehension of a safety-relevant state.

- `INSTANT_MILLIS` (100ms) — toggles, selection, badge changes.
- `STANDARD_MILLIS` (200ms) — content swaps, banner enter/exit.
- `EXPRESSIVE_MILLIS` (300ms) — sheets, full-surface transitions.

Under reduced motion, degrade to opacity or nothing — do not merely run the same
animation faster. The setting expresses a sensitivity, not impatience.

## Elevation

Depth via Material 3 tonal surfaces, not drop shadows, which read as mud in dark mode.
Levels are semantic: `flat` · `raised` · `floating` · `overlay`.

## Colour and iconography

Cirava owns its palette. Material You dynamic colour is off by default and semantic
roles are never wallpaper-derived (ADR 0002), because a danger state that shifts hue per
device is a safety defect.

**Semantic role discipline:**

- `danger` is reserved for genuine safety events. A stale location is *uncertainty*, so
  `FreshnessBadge` uses `warning` — overloading `danger` would blunt it where it matters.
- `success` / `warning` / `info` carry status, never brand decoration.

**Iconography:** one family, one optical weight, a closed set for state and safety
meanings, and safety icons are never reused for other purposes. Phase 1 adds no icon
dependency: `FreshnessBadge` draws its glyph, which keeps the set closed and the
dependency graph clean.

## Circles UX

The circle detail screen establishes the mental model top to bottom: **identity →
people → what is shared → what I can do → actions**. "What is shared" is an honest
reserved area — it says nothing is shared yet rather than showing a map of nothing.

Permission is never communicated by colour alone and never by a disabled button alone:
every action the evaluator refuses shows its reason in words ("No — hand ownership to
someone else first"), and the "What you can do here" section renders the evaluator's
real decisions with their basis. Role labels are always spelled out.

Temporary circles are visually distinct everywhere they appear: the kind label reads
"Ends in 1d 4h" instead of "Ongoing", and the detail screen carries a banner stating
that everyone's membership ends with the circle. A temporary circle that looked like a
permanent one would be a permanent one in disguise.

Creation forks on one question — *ongoing, or for an occasion?* — before anything
else is asked.

## Location UX (Truth-in-Location)

The "Your location" screen is the engine's own surface and the template every later
location surface follows. It is deliberately **not a map**: the position is shown as
numbers with its accuracy and age beside it, because a dot on a map claims a certainty
Phase 5 cannot yet verify. Nothing on it is decorative and no state is invented.

**Every position is shown with four facts, or not at all:**

| Fact | Component | Encoding |
|---|---|---|
| How old | `FreshnessBadge` | shape + label + real age ("18 min ago", never "just now") |
| How precise it may be, and how accurate this one is | `AccuracyIndicator` | "Approximate · within ~2000 m" — two facts, two words; radius omitted when the platform gave none |
| Where it came from | `LocationCopy.source` | "Source not reported" when the provider is fused — honesty over guessing |
| Whether it is current | headline | "Last known position" is a different headline from "Precise location" |

**Every reason a position is missing is a different screen state**, each with the one
remediation that can actually work: no permission → *Allow location access*;
permanently denied → *Open app settings* (never another dialog); phone location off →
*Open location settings*; idle → *Start*; acquiring → *Stop*. These map one-to-one onto
`LocationTruth` (ADR 0009), and `LocationCopyTest` pins that a stale reading never
reads as live and that no text ever contains the coordinate.

**Caveats qualify, never replace.** Battery saver, background restriction, a mocked
provider and a clock disagreement appear as `DegradedBanner`s above the state, in the
same words the engine would use to explain a missing update.

**Consent is on the same screen.** "Who may see this" is answered from real grants:
with one local account it honestly reads "No one", and the footer says nothing leaves
the phone. `SharingIndicator` reflects grants, not membership. There are no share/stop
controls yet — a control whose full lifecycle (reciprocity, audit) does not exist would
be a promise the app cannot keep (ADR 0012).

**The permission dialog is launched only from a tap**, both permissions together so
Android 12+ can offer approximate-only, and never during onboarding or sign-in.

Circle detail's "What is shared" now reads the same grants in both directions per
member ("they can't see your location · you can't see theirs") and says plainly that
choosing to share arrives with the Cirava service.

## Map and places UX

The map is a rendering surface for the Phase 5 truth, not a new source of it. Every
mark on the canvas is built by `MapPresenter` from the same `LocationPresentationModel`
the location screen shows, so the two can never disagree.

**A blank map never means "no location."** Availability of the *map* (a key was built
in) and availability of a *position* (permission, services, a sample) are separate
facts with separate copy: "Map isn't configured on this build" keeps the location card
and the places working underneath it.

**The canvas is never the only place information lives.** Below it: the own-location
truth card with the same remediations as the location screen, the selected marker in
words, and an "On this map" list of every marker's accessible description ("Your
location, updated 8s ago, live, precise, within about 20 metres."). TalkBack reads that
list; the canvas is decoration for it.

**Freshness and accuracy on the canvas, without colour alone:** the marker title
carries freshness and age; stale and last-known markers are translucent; an accuracy
ring is drawn only from a real radius, dashed for approximate; a member marker's title
ends with why it is there.

**Camera:** follows the person until they pan; then it stays put until Recenter.
Nothing yanks the view back.

**Places:** private by default and labelled so on every surface ("Private — only you ·
Added by you"). Creation is a name over a coordinate the person already chose — a
long-press, "Save this spot" for the view centre, or "Save here as a place" from their
own position (the non-map path, and the only one on a build without a key). Search is
absent and says so: "Place search isn't available on this build yet."

**A store that cannot be trusted says so** and offers exactly one action, clearing it,
with the consequence stated.

## Notification UX

**Important > frequent.** Cirava notifies because an event matters to the person, not
because it happened. Every notification passes the same pure policy, in the product's
order of respect: the person's own switch, never twice, not while they are looking
(then it is a line in the app), not during their quiet hours (then it waits, and
shows in-app when they return), not beyond a circle's attention budget (then it folds
into "3 updates in Family"), and only then delivered — grouped per circle, except
security, which stands alone.

**Words that claim nothing they cannot show.** "Someone invited you to join Family."
"Someone stopped sharing with you." "Your Cirava session ended." No names (there are
none yet), no ids, no places, no positions. On the lock screen, less still: "New
activity in one of your circles."

**Tapping is a question, not a key.** A tapped notification asks the evaluator *now*;
if the answer changed, the person sees "This isn't available to you any more", not the
circle. Signed out, they see sign-in.

**Settings are five real things**: circle activity, location sharing, safety activity
(check-ins starting and ending), driving activity (someone who shares it starting or
ending driving mode), quiet hours — and the honest permission state with the
one action that can change it. Safety alerts and security notices say plainly that
they cannot be switched off here.

**Permission is asked with a reason**, from the settings screen or a banner, never at
launch. The in-app banner is the notification's twin: same words, same "Open" route.

## Safety UX

**Calm by default.** Safety lives one tap from Circles ("Safety" in the header) and,
only while something is running or open, one quiet line on the Circles screen
("Safety: check-in running · ends in 42 min"). The rest of the app never looks like an
emergency dashboard; there is no red, no pulse, no siren.

**Two actions, both deliberate.** *Start a check-in* is a form: who (a circle you are
in, with how many others), how long (30 min / 1 h / 2 h / 4 h), what kind (a check-in,
or "heading somewhere" with a label you type — never a map pin), an optional note that
stays on the phone. *Ask for help* is two steps — a button, then a dialog that names
the circle and says what it is not ("not an emergency call") — nothing happens on the
first tap.

**One honest line everywhere an audience is implied**: "Alerts are recorded on this
phone. Cirava can't yet deliver them to anyone else's phone — if you need someone now,
tell them directly." It appears on the safety home, the start form, the help dialog,
every alert, and settings. "If you're in immediate danger, call your local emergency
number. Cirava does not contact emergency services." sits under the actions.

**States say what the system knows.** A running check-in shows "Ends in 42 min" (whole
minutes, never seconds of false precision) and "until 18:30". Past its time: "Time is
up — confirm you're okay". An alert shows "Open — nobody has acknowledged it yet" /
"Acknowledged by 1 person" / "Resolved — confirmed okay at 18:41", and the delivery
truth: "2 people in the circle · 1 acknowledged on this phone · 1 not reachable from
this phone (no remote delivery yet)". A miss found late says when it was due and when
the phone noticed.

**"I'm okay" is always the same button**, whatever state the person is in: it
completes a running check-in or resolves the alert a miss raised. An audience member
sees "I've seen this" and "Open the map" — with the reminder that a position is there
only if the subject chose to share it.

**Unavailable is a state, not an error.** A store that fails integrity says "Safety
records can't be read" and offers one action (clear and start again); a tapped alert
the person may no longer see says "This isn't available to you any more" and shows
nothing from it; no circle yet → "A check-in needs someone to check on you".

**Settings are two defaults and the plain rules**: default circle, default length,
then the explanations — who can act, when a deadline is noticed, what stays on the
phone, that alerts carry no location, retention, and what cannot be muted.

**Accessibility:** every card carries a merged content description ("Check-in, Family
is waiting, ends in 42 min"); audience rows are radio-role selectable; no state is
conveyed by colour alone; targets are Material buttons.

## Driving UX

**One large control, and nothing that invites interaction.** Driving mode is
reached from Circles ("Driving" in the header). Not driving: a single tall "Start
driving" button and the read-out. Driving: "Driving mode on · since 08:26 · 42 min",
who can see it, and a single tall "End driving" button — no confirmation dialog,
because a session can simply be started again; no animation, no popups, no small
controls. Circles carries one quiet line ("Driving mode on since 08:26") while a session
runs, and nothing otherwise.

**"What Cirava can see right now"** is the product principle as a panel: the
confidence in words ("The phone looks like it's in a moving vehicle" / "Cirava can't
tell whether the phone is moving"), each reason as a sentence ("The last location is too
old to say anything about now."; "The speed has stayed high for over a minute."), the
Phase 5 location line with its age and caveats, and one fixed sentence: Cirava only
sees anything while it is open on this screen, doesn't run in the background, and
doesn't use motion sensors.

**Words that judge nothing.** "Vehicle-like speed", "walking pace", "faster than
walking" — never "speeding", never a limit, never a score. "Driving mode is not
navigation, not a speed limit, and not a score" sits under the start button.

**Phone use is a count with a caveat.** "2 interactions observed: Cirava opened 1×,
screen turned on 1×." followed always by "Observed while Cirava was running. Cirava
can't see everything the phone is used for." The switch that turns counting off says
"Counts only — never what was on the screen."

**Sharing is a radio list**: Private / each circle you are in — "whether you're in
driving mode, never where you are" — and the settings say plainly that no other phone
can be told yet.

**Recent is a summary line per session**: "08:26 · 42 min · up to vehicle-like speed ·
2 interactions observed · Ended", and "Ended without you (nothing observed for a long
time)" for an abandoned one; kept 7 days, "no route, no positions".

**Unavailable is a state, not an error**: a store that fails integrity says "Driving
records can't be read" with one action; a read-out with no fix says what it is waiting
for; the safety check-in, if one runs, is shown read-only with a link — driving never
touches it.

## Messaging UX

**Reached from Circles, never a hub.** "Messages" sits in the Circles header, with one
quiet line ("Messages: 2 unread") when there is something unread and nothing otherwise.
The list is conversations by latest activity, pinned first, archived under a fold;
each row is the title (circle name, or the person's local label, or their identifier),
one preview line, the time, an unread count. While no remote is connected the list
carries one sentence: "Messages stay on this device until messaging sync is available."

**A message says what this phone knows.** Under every message of mine: the time, then
"Waiting to send" — and only after a real acknowledgement "Sent" or "Delivered"; a
failure says why ("Couldn't send · messaging couldn't be reached") with "Retry sending"
in the message's actions. "Edited" and "Message removed" are states, not tricks.

**The unread line stays where reading started.** "New messages" marks the first
unread message when the conversation is opened and stays for the visit; reading is
recorded as the person scrolls, and the line is not pulled out from under them.

**Long-press, not chrome.** A message's actions live behind a long press: six reactions,
edit (own), retry (failed), delete for me, delete for everyone (own) — the last with the
honest note "Removed here now. Other phones will be told when messaging sync is
available."

**New conversation is two short lists.** The circles the person is an active member of
("Message Family") and the people they share one with — with a local "Name" for each,
"Only you see this name. It stays on this phone and is never shared." Nobody outside a
shared circle appears; there is no search field.

**Details are three switches and the people.** Pinned, Muted ("Security and safety
alerts are never muted."), Archived ("Nothing is deleted and nobody is told."); the
participants; "Leave conversation" for a private one (with a confirm that says the
other person keeps their copy) and "To leave this conversation, leave the circle." for a
circle one. Every conversation ends with "Only the people in this conversation can see
it. Phone-use, location, safety and driving state never appear here."

**Unavailable is a state, not an error.** A conversation whose relationship ended says
"This conversation isn't available to you any more" and why; a store that fails
integrity says "Messages can't be read" with one action, "Clear conversations"; a
signed-out phone shows "Sign in to see your messages" and holds nothing.

**Messaging settings is one switch**: "Share read receipts", off by default, with
"Off, nobody is told." — and a link to notification settings, where "Messages" is its
own switch.

## Notification philosophy

**Anomaly-first.** "Sara hasn't arrived at school by 08:30" — not "Sara entered
geofence", "Sara left geofence", "Sara's battery changed".

- A notification budget per circle per day; grouping and digests before individual
  alerts.
- Quiet hours respected.
- Every alert explains why it fired.
- **Safety-critical alerts bypass every budget and never batch** — implemented in Phase 8
  as `Urgent` (a help request or a missed check-in reaching its audience; ADR 0022);
  still deduplicated, still a line in-app when the person is looking. The budget exists to
  protect attention so that the alerts that matter still land.
