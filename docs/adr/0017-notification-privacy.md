# ADR 0017 — Notification privacy

**Status:** Accepted (implemented in Phase 7)
**Date:** 2026-09-16

## Context

Notifications appear on lock screens, in the shade, on watches, and in other apps'
listeners. Cirava's most sensitive facts — where someone is, which circle they are in,
who shared what with whom — must not leak through a channel the app does not control.

## Decision

1. **Templates name nobody.** `NotificationTemplates` refer to people by relationship
   ("someone", "the owner", "a member") — the domain has no display names, and an
   account id is not a name. A circle's name appears only in the unlocked text.
2. **No place, coordinate, address, token or invitation secret** exists in any
   template. A JVM test renders every kind and asserts the absence of the domain's
   sensitive strings; the lock-screen text is additionally asserted not to contain the
   circle name.
3. **`VISIBILITY_PRIVATE` with a public version** on every notification: the lock
   screen shows "New activity in one of your circles" / "A location-sharing change" /
   "A Cirava security notice" and nothing more.
4. **The payload is a typed target, not content.** The content intent carries
   `NotificationTargetCodec`'s two strings (type, id). Nothing else is attached, and a
   target is not authorization (ADR 0018).
5. **Reason codes, not text, in diagnostics.** `DecisionRecord` holds identifiers and
   enum reasons; nothing renders a notification's text into a log.
6. **Only what exists.** Place creation and deletion stay in-app (a snackbar); a
   person's location never becomes a notification of its own — a sharing *change* is
   the event, never a position.

## Consequences

- Notifications are less specific than they could be ("Someone invited you…"). This is
  the intended trade: the app, after unlock and authorization, is where detail lives.
- When display names arrive with the backend, they may enter the unlocked text only;
  the public version stays as it is.
