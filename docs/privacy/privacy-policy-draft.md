# Cirava privacy policy — DRAFT

**Draft for the owner and their legal adviser** (docs/adr/0051). Every statement below is checked
against `data-inventory.md` and the code as of Phase 21. Placeholders in [brackets] are the owner's to
fill. Not legal advice; not published.

---

**Who we are.** Cirava is operated by [legal entity, address]. Contact: [privacy email].

**What Cirava is for.** Letting people in a circle — usually a family — see where each other are when
they choose to share, check on each other, plan together, message and call.

**What we collect, and why**

- *Your email address*, to sign you in. We send you one-time codes; we keep a hash of each code for ten
  minutes.
- *Your location*, only while you share it and only for the people you chose. We keep your latest
  point while you share, and a trail for [1 day]. You can delete the trail at any time.
- *What you put in*: circle names, messages you write, tasks, lists, events, announcements, check-in
  notes, automations, the names, numbers and email addresses of emergency contacts you add. If you turn on
  "tell my circle when I arrive" for a saved place, the place's name goes into that rule and into the message
  your circle receives; the place's position stays on your phone.
- *Records the service needs to work and to stay secure*: your devices and sign-ins, who viewed your
  location (so you can see it), safety alerts about you, call times (not their content).

**What we do not collect.** The audio or video of calls (they go directly between the two phones,
encrypted); your contacts book; advertising identifiers. We do not sell data and show no ads.

**Who else receives data**, only where we have configured them: [Firebase Cloud Messaging] receives a
token to wake your phone, never content; [Brevo] receives your email address to send sign-in codes, and an emergency contact's email address, with
your name and email address, when we tell that contact they were added or that you asked for help (never your
location);
[Google Maps Platform] receives map and place requests and, for route planning, a start and a
destination; [Anthropic], only if the assistant is turned on, receives your question and simplified
information about your circle — never coordinates, messages or contact details; an [SMS provider], if
configured, receives an emergency contact's number when an alert is sent to them.

**How long we keep it.** [Table from `data-inventory.md`: location trail 1 day; safety records 72 hours
after they end; driving summaries 90 days; calls and assistant records 30 days; the rest until you
delete it or your account.]

**Your rights.** In the app, under Privacy & data, you can see what we keep, download all of it as one
file, delete your location trail, and delete your account. Deleting your account takes effect after
[7 days], during which signing in again cancels it; after that everything that is yours is removed
from our servers, and what you shared with others (a message in their conversation) no longer names
you. [Add jurisdiction-specific rights and the right to complain to a supervisory authority.]

**Children.** Cirava is not directed at children under [13 / 16 in the EU and UK]. [See
`children-and-families.md` — the owner must decide before release.]

**Security.** Data in transit is encrypted (HTTPS); data on your phone is encrypted with a key held by
the phone's secure hardware; sign-in codes and tokens are stored only as hashes.

**Changes.** [How changes are announced.] Last updated: [date].
