# ADR 0022 — `Urgent` priority, the safety channel and safety event addressing

**Status:** Accepted (implemented in Phase 8; revises ADR 0016 §4–§5)
**Date:** 2026-09-16

## Context

ADR 0016 reserved `Urgent` "for the safety phase and its bypass rules" and kept three
channels "for three meanings". Phase 8 has to decide what is genuinely urgent, what
it may cross, how it is kept from becoming noise, and what the lock screen may say.

## Decision

1. **Exactly two urgent facts.** `EventPriority.Urgent` is reserved — enforced in
   `CiravaEvent`'s constructor — for a *request for help* and a *missed check-in*
   reaching their **audience**. The subject's own line about their missed deadline is
   `Important`; a check-in starting is `Normal`; ending or cancelling is
   `Informational`. Nothing else may be urgent.
2. **What Urgent crosses, and what it does not.** In `NotificationPolicy`, after the
   switch and the dedup checks and the foreground check, an Urgent event is delivered
   immediately: it crosses **quiet hours** and the **attention budget**. It is still
   **deduplicated** (the same alert is one notification), still a **line in the app**
   when the person is looking (never a heads-up over the screen they are on), and
   still subject to Android's own channel settings.
3. **Un-mutable by design.** `NotificationPreferences.safetyEnabled` governs routine
   safety activity only; `isEnabled(category, priority)` returns true for Urgent
   whatever the switch says. The settings screen says so in words.
4. **A fourth channel, one meaning.** `cirava.safety` — "Safety alerts", HIGH — carries
   alerts (Urgent to the audience, Important to the subject) so a person can give
   them their own sound and Android cannot mute them together with circle chatter.
   Routine safety activity (a check-in starting) stays on "Circle activity". Safety
   notifications group under `safety:<circleId>`, apart from circle chatter, so a
   folded "3 updates in Family" never hides an alert.
5. **Addressing** (`SafetyEventAdapter`): the subject hears only that their deadline
   passed and that someone has seen their alert; everyone else hears about a session
   or alert only while an active member of the audience circle, re-read from the
   repository at event time. An acknowledgement is for the subject alone.
6. **Lock-screen privacy** (ADR 0017 unchanged): templates use "someone", name a
   circle only in unlocked text, and never carry the note, the journey label, a
   position or an identifier. The public version is "A safety alert needs your
   attention" for alerts and "Safety activity in one of your circles" otherwise.
7. **Abuse and fatigue.** One running session per person; one open help request per
   person per circle (a repeat returns it); a miss recorded once per session; dedup by
   alert id; the audience is only ever a circle the subject is an active member of. A
   person cannot make Cirava alert someone who has not agreed to be in a circle with
   them.

## Consequences

- `NotificationPolicyTest` covers the switch, quiet hours, the budget, dedup and the
  foreground for Urgent; `AndroidNotificationDeliveryTest` and `SafetyFlowTest` see
  the real channel on hardware under granted and denied permission.
- ADR 0016 §4 ("`Urgent` arrives with the safety phase") is fulfilled; its §5 order
  gains one step after the foreground check.
