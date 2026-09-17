# ADR 0027 — Conversations: the circle relationship, membership intervals and join-forward history

**Status:** Accepted (implemented in Phase 10)
**Date:** 2026-09-17

## Context

Cirava's relationships are circles (ADR 0007–0009). Messaging must rest on them
without becoming a second social graph: no contacts, no search, no directory, no
"friend" concept. A person who joins a family circle late must not inherit the family's
past; a person removed from a circle must lose its conversation at once, not at the
next app restart; and none of this may depend on a backend that does not exist yet.

## Decision

1. **Two kinds of conversation, one per relationship.**
   - A **circle conversation** belongs to exactly one circle (`Conversation.circleId`
     non-null ⇔ `ConversationKind.Circle`). There is one per circle, created on first
     use by any active member and found again through `MessagingIndex.circleIndex`.
   - A **direct conversation** is between exactly two people who are active members of
     at least one shared active circle (ADR 0028). There is one per pair, indexed by
     `DirectPairKey` — the two account ids sorted and joined — never by either identity
     alone. It has no circle of its own.
2. **Membership is an interval, not a flag.** `ConversationMembership(conversationId,
   accountId, state, joinedAt, leftAt)`. `Active` has no end; `Left` and `Removed` are
   terminal for *this* interval. A later rejoin is a **new interval with a new
   `joinedAt`** — the old one is replaced, never extended backwards.
3. **Join-forward history (decision A).** A message is visible to a member only if
   `membership.covers(message.createdAt)`: `createdAt >= joinedAt` and, once the
   interval has ended, `createdAt <= leftAt`. `joinedAt` is the instant this phone's
   reconciliation first saw the member active in the circle. It is never backdated:
   a reconciliation that runs later leaves an existing `joinedAt` alone, and the
   ingestion boundary refuses any remote message older than the interval. Nothing from
   before a person joined is ever stored on their phone.
4. **Membership of a circle conversation is reconciled from the circle (decision G).**
   There is no second "join the conversation" tap. `MessagingService` reconciles on
   every read and write that touches a conversation *and* on every circle event
   (`CircleRepository.events`): active circle members become active conversation
   members from now; a member whose circle membership is no longer `Active` (left,
   removed, expired) becomes `Removed` now; a circle that is no longer active closes
   the conversation and ends every membership. A direct conversation closes when the
   two people no longer share an active circle as active members.
5. **Terminal at once, cache purged (decision B).** The moment the owner's own
   membership becomes terminal, the conversation's cached messages, outbox and draft
   are deleted from this phone (`MessagingRepository.deleteConversation`), the
   conversation stays in the index as a record that access ended, and the evaluator
   (ADR 0028) denies every action on it. Because reconciliation also runs on circle
   events, a person who is looking at the conversation sees "This conversation isn't
   available to you any more" without navigating.
6. **Leaving is a direct-conversation act.** A person may leave a direct conversation
   (`LeaveConversation`, allowed even when it is closed); the other person keeps their
   copy. A circle conversation cannot be left on its own — "To leave this conversation,
   leave the circle." — because its membership *is* the circle membership.
7. **Everything above is decided on each phone from what that phone knows.** Two
   phones may therefore hold different `joinedAt` values for the same person until a
   backend becomes the authority; the client is never the final authority on
   membership (ADR 0028) and the backend, when it exists, will reconcile intervals
   from its own membership log. Until then no phone can see anything another phone
   has not sent it through the ingestion boundary (ADR 0030).

## Consequences

- No conversation exists without a relationship that already exists; no relationship
  is created by messaging.
- A late joiner's screen honestly starts at the day they joined; "Anyone who joins
  later sees only what comes after they join" is stated in the conversation's details.
- A removed member's phone holds nothing readable from the conversation from the next
  reconciliation on; the JVM and hardware suites prove both the purge and the refusal
  of later remote messages.
- Rejoining a circle starts a clean interval; removal-era messages never arrive.
- Per-phone `joinedAt` is a known, documented divergence until a backend exists.
