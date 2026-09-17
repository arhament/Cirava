# ADR 0028 — Messaging authorization on the one evaluator, and the direct-conversation policy

**Status:** Accepted (implemented in Phase 10)
**Date:** 2026-09-17

## Context

Every protected read and mutation in Cirava passes through `PermissionEvaluator`
(ADR 0009): one pure function, the client never the final authority. Messaging adds a
resource that is not a circle — a direct conversation has no `circleId` — which forced
the first widening of `Resource` since Phase 3. The widening had to be exact, and it
had to preserve every existing guarantee for every existing action.

## Decision

1. **Seven new actions**: `ViewConversation`, `SendMessage`, `LeaveConversation`,
   `EditOwnMessage`, `DeleteOwnMessage`, `ReactToMessage` on a conversation, and
   `StartDirectConversation` on a member.
2. **`Resource.circleId` is nullable only for `ConversationResource`.** Every other
   resource still carries a non-null circle. `AuthorizationContext.circle` is nullable
   for the same reason; the circle gate answers `ResourceMismatch` when the context
   has no circle, so a null can never open a circle-gated action. `CircleAuthorization`
   answers `CircleNotFound` for a null circle id. `MessagingAuthorizationTest` proves
   that every circle-gated action is denied as a mismatch on a context without a circle.
3. **The conversation rule runs before the circle gate**, after the own-record safety
   rule. It requires, in order: the resource is the conversation the context describes
   (else `ResourceMismatch`); the context's conversation membership exists and is the
   subject's own (else `NotAConversationMember` / `ResourceMismatch`); it is not
   terminal (else `ConversationMembershipEnded`); the conversation is open unless the
   action is `LeaveConversation` (else `ConversationClosed`); and, for a circle
   conversation, the context's circle is the conversation's circle, active, with the
   subject's circle membership `Active` — the same `CircleNotActive` /
   `MembershipNotActive` / `NotAMember` answers as every other circle action. The
   basis is `ConversationMember`. **No role is read**: the owner and admins of a
   circle have no entry into a conversation they are not in, and no extra power inside
   one they are.
4. **Own-record facts stay in the service.** Sender-only actions (edit, delete for
   everyone) are authorized by the evaluator as conversation actions and then held to
   the sender by `MessagingService` (`NotTheSender`). Delete-for-me needs no sender
   check — it is a presentation fact about the owner's own phone.
5. **Direct conversations (decision D).** `StartDirectConversation` is evaluated on a
   `MemberResource` through the ordinary circle gate plus an active target
   (`ActiveMembership` basis): both people must be active members of the same active
   circle, and the subject cannot target themself. The service additionally finds the
   set of shared active circles for the candidate list and refuses `NoSharedCircle`
   otherwise. Exactly one direct conversation exists per pair (`DirectPairKey`); a
   second start returns the first. There is no search, no directory and no way to
   address anyone outside a shared circle. A direct conversation closes when the pair
   no longer share an active circle (ADR 0027).
6. **Every read re-authorizes now.** The list, the detail, the notification adapter and
   the notification target resolver all call the same rule at the time of the read;
   a notification tapped after removal resolves to *Unavailable*, never to the
   conversation.
7. **The backend is the authority when it exists.** Every gateway operation carries
   the ids the backend needs to decide again; a `SyncAck.Unauthorized` marks the
   message `Failed(Unauthorized)`, not retryable.

## Consequences

- One evaluator, one truth: the authorization matrix for conversations is a JVM test
  (`MessagingAuthorizationTest`), and the same function answers the screens, the
  service, the notification adapter and the resolver.
- Membership ≠ authorization holds: a stale conversation membership record does not
  open a circle conversation whose circle membership has ended, and an active circle
  membership does not open a conversation whose interval has ended.
- The widening of `Resource` added no new path for any existing action; the tests for
  the previous phases were unchanged and still pass.
