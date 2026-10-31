# ADR 0045 — Messaging synchronisation and the safety gateway

**Status:** Accepted (implemented in Phase 16; no new external provider, no new credential)
**Date:** 2026-09-27

## Context

Phase 10 built messaging for one phone: circle and direct conversations, an encrypted local store,
reactions, edits, delete-for-me and delete-for-everyone, drafts, read positions, join-forward
history. It also built, and deliberately left unbound, the whole boundary a server would need —
`MessagingSyncGateway` with `send`/`pull`/`acknowledge`, the `RemoteChange` vocabulary,
`MessagingSyncCursor`, `serverSequence`, and a `DeliveryState` whose doc says `Sent` and `Delivered`
are *"only ever set from a real acknowledgement"*.

Phase 8 did the same for safety: `SafetySession`, `SafetyAlert`, acknowledgement by the audience,
resolution by the subject, and a `SafetySyncGateway` with one method and no implementation, so every
audience delivery honestly read `AwaitingRemoteCapability`.

So Phase 16 is not a redesign. It is the server side, the bindings, and the handful of places where
the Phase 10 shape genuinely did not reach. The audit that opened the phase found only five:
a direct conversation has no circle and every realtime and push path was circle-keyed; there was no
cursor-based sync endpoint anywhere to model one on; `SafetySyncGateway` was a *delivery* boundary
and could not bring an acknowledgement home; the offline queue had no drain; and
`CircleAuthorityParityTest` skipped every conversation and safety case, so no messaging or safety
rule had ever been proven against a real row.

## Decisions

1. **The server is the authority for what was said, in what order, and who may read it.** The
   phone's encrypted store becomes a bounded cache plus the queue of what it has not managed to send
   yet. Two devices cannot agree on an order neither of them assigned, and a message that exists only
   on the phone that typed it is not a message anybody received.

2. **The client's ids are kept, never replaced.** `client_message_id` is the id the sending device
   generated and `operation_id` is the identity of that attempt. `UNIQUE (conversation_id,
   client_message_id)` makes idempotency a **constraint** rather than a convention: a retry after a
   lost response returns the message that already exists, with the sequence it already had, and two
   retries arriving together are settled by the index. The response says `duplicate` explicitly
   rather than leaving it to be inferred.

3. **The wire speaks the client's ids, scoped by conversation.** The server keeps an id of its own
   and never sends it. The domain says a backend *"may add its own id beside it, never instead"*, and
   a route keyed on the server's id would force every phone to learn a second name for something it
   already named. Client ids are unique per conversation, which is why every message route lives
   under one. Internally the read position stores the server's id and a left join translates at the
   boundary — both names kept, neither leaked.

4. **Order is server-assigned, per conversation, under the conversation row's own lock.** Device
   clocks are recorded (`client_created_at`) and never used to sort: a wrong clock must not be able
   to place a message before one that was already delivered.

5. **One append-only change log is the cursor's spine.** Every change — a message, an edit, a
   deletion, a reaction, a read position, an acknowledgement, a membership move — appends exactly one
   row at a sequence from the same allocator. Catching a device up is therefore one indexed query
   against one cursor, instead of six queries whose limits would have to be reconciled so that
   nothing is skipped when one of them truncates. The log holds **references only** — a kind, a
   message id, an account id, a time — so it never becomes a second copy of the history, and pruning
   it throws away bookkeeping rather than conversation.

6. **Delivery states have real sources, and a table says so.** `Sent` means the server durably
   accepted the message. `Delivered` means a recipient device called the acknowledgement endpoint.
   FCM acceptance, a published WebSocket frame and a dispatched outbox row set nothing.
   `DeliveryTransitions` makes this structural rather than conventional: nothing reaches `Sent`
   except from a state that has not been sent, `Delivered` is reachable only from `Sent` — nobody
   receives what the server never accepted — and neither settled state ever goes backwards.

7. **Read receipts stay opt-in, and travel as a message id.** Default off, as Phase 10 shipped them.
   A sequence would be ambiguous between a device's local order and the server's, and the two must
   never be compared. From outside, "has not read it" and "is not telling you" are indistinguishable,
   deliberately: the server does not disclose an unshared position in the conversation read or in the
   change feed.

8. **Realtime for messaging is delivered by account, not by subscription.** This is the one place the
   existing architecture did not reach. Every other frame is addressed to a circle a connection has
   asked to follow; a direct conversation has no circle to ask about. The hub already keeps a
   connection index per account, so the recipients the server derived from conversation membership are
   woken directly. That is safe because a frame carries a kind, a sequence and an id and no body: the
   phone then reads the conversation through the authorized endpoint, where membership is checked
   again. Not having a subscription to filter on therefore costs nothing and removes a whole class of
   "did this device remember to subscribe" bugs.

9. **A realtime frame is a nudge, not a delivery.** `SocketMessagingDelivery` turns a frame into a
   pull **from the stored cursor**. So there is exactly one path by which a message enters a phone,
   and a frame that was lost, duplicated or arrived out of order cannot produce a different outcome
   from one that arrived cleanly. Pulling with no cursor would re-read every conversation on every
   frame, which is the unbounded refetch that makes a chat app expensive to run.

10. **FCM wakes a phone for a new message and nothing else.** An edit, a reaction, a read position
    and an acknowledgement all reach a connected device over realtime and a disconnected one on its
    next sync. Waking somebody for a thumbs-up is how people learn to turn notifications off. The
    outbox payload carries ids and a sequence and no words, so a row sitting in a queue is not a
    second copy of the chat and a payload that leaked to a log or a platform service would disclose
    that something happened and not what. Recipients come from conversation membership, because a
    direct conversation has no circle to derive them from.

11. **Messaging keeps its own offline queue, and this is a deliberate divergence.** The phase brief
    asked for the planner's queue to be reused. `PlannerOutbox` **collapses by key**, which is right
    for "mark read" and catastrophic for sends — two messages must never become one intent, as the
    brief itself says in the next paragraph. Messaging's existing queue already satisfies every
    requirement: encrypted with the same Keystore record format, versioned and fail-closed, bounded
    by retention, ordered by local sequence, and idempotent on replay through `OperationId`.

    What it lacked was a **drain**. `retry` was explicit and foreground, so a person had to notice a
    failed message and tap it: "waiting to sync" was true and stayed true, and a message typed in a
    tunnel never left by itself. A session becoming usable now drains it, oldest first, outside the
    service's lock. A dead network or a rate limit ends the drain — the next message would meet the
    same wall, and a queue that hammers a closed connection is how a battery goes — while a refusal
    about one message is stepped over.

12. **The safety gateway grew, and the reason is recorded on the interface.** `publish` could carry
    an alert out and report a per-person status, which was the right shape while the only question
    was "did it leave the phone". It is the wrong shape for a synchronised feature: an
    acknowledgement is made on somebody *else's* device, so a delivery boundary cannot bring it back;
    a subject with a flat battery has to be able to learn on waking that three people saw their
    alert; a phone that missed a frame has to catch up. So it gained a read and the acts only a
    server can carry.

13. **The server now notices a missed check-in.** Until Phase 16 only the subject's own device could,
    which meant a flat battery meant nobody was told at all — the exact circumstance a check-in
    exists for. The five-minute maintenance pass observes it, and records **when it was noticed**
    rather than when the deadline passed: a phone that was off does not make the observation
    retroactive, and the gap is shown rather than hidden.

14. **Safety carries no coordinate, anywhere.** Not in V012, the contracts, the service, the routes
    or the gateway. A safety record is identifiers, times and states (ADR 0019); where somebody is
    remains the location cloud's question under its own grant, so an alert cannot become a way around
    a location decision. A test reads the response as text and fails on `latitude`, `longitude`,
    `coordinate`, `polyline` or `accuracy` appearing in it.

15. **Safety is not inserted into `messages`.** If a safety notice ever needs to appear in a
    conversation it will be modelled as its own typed artefact with its own retention and
    authorization. A system message faked into the conversation table would acquire a conversation's
    semantics — editable, reactable, deletable by its "sender" — which none of them should be.

16. **No escalation.** No emergency-services field, no external contact, no automatic anything.
    Phase 16 synchronises the workflows ADR 0019 built and invents none; escalation needs its own
    product and legal review.

17. **A refusal that means "not yours at all" is reported as absent.** `NotAConversationMember`,
    `ConversationMembershipEnded`, `MembershipNotActive`, `NotAMember` and `CircleNotActive` become
    404. A 403 on an id still confirms the id exists, and for a direct conversation that is a
    disclosure about two people. `ConversationClosed` and `NotTheSender` stay refusals: somebody who
    can read a conversation is entitled to know why an action in it was refused.

18. **Ownership is the rule's answer, not the caller's.** `Resource.MessageResource` carries the
    message and **its sender**, and the evaluator refuses somebody else's message itself. Before
    this, `EditOwnMessage` was allowed on the conversation alone and `MessagingService` checked
    `senderId != me` afterwards — so `NotTheSender` was a reason the rule declared and never
    returned. That is safe with one caller on one device and unsafe the moment a server accepts the
    same action from anywhere. The third application of a principle `TripResource` (0043) and
    `GatheringResource` (0044) already state.

19. **Messages are not dropped for age.** A conversation *is* the history a family expects to keep,
    and a chat that quietly deleted itself after a week would be broken rather than private. What is
    bounded is everything around them: the change log is pruned after thirty days, and a conversation
    nobody is in any more is closed and then dropped thirty days later — the only path by which a
    message goes for age, reached only after the conversation itself has been dead the whole time.
    Closed rather than deleted first, because leaving is not a request to take what was said away
    from the other person.

20. **Cirava does not claim end-to-end encryption, and says so in the contract.** The transport is
    TLS and the server can read message bodies, because it has to in order to store, order and
    deliver them. That is written into `MessagingContracts` and `SECURITY.md` rather than left to be
    inferred from a schema, because it is the one thing this product cannot afford to be vague about.

21. **What the safety screens promise about reaching people is read from the build, not compiled into
    it.** `SafetyCopy` said "Cirava can't *yet* deliver them to anyone else's phone" as a `const`.
    That was exactly true while `SafetySyncGateway` had no implementation, and this phase made it
    false. A sentence written as a fact about the code rather than a reading of it will age into a
    falsehood silently, and on a safety screen the understating direction is the dangerous one:
    somebody told nobody had been reached might not call the person they should have.
    `remoteLimitation(remoteDeliveryAvailable)` returns null when delivery works — the caveat
    disappears rather than being replaced by a different caveat — and `helpRecorded(alert)` reads the
    alert's own per-person delivery rows. `SafetyHost` exposes the flag so the screens cannot guess.

## Consequences

- Messaging is genuinely cross-device: a message sent on one phone appears on another, in the same
  order on both, whether the second was connected, asleep or offline for a day.
- A message typed with no network leaves by itself when the network returns.
- `Delivered` means a device said so. Nothing else in the product can produce it.
- Safety state is server-authoritative where synchronised, and a missed check-in is noticed even when
  the subject's phone is off.
- Messaging and safety rules are now proven against real rows on both sides of the wire, which they
  never were before.
- Account deletion works, which it previously did not: `circles.created_by` was `ON DELETE RESTRICT`,
  so purging any account that had created a circle failed and the account stayed.

## Defects this phase surfaced

Recorded because each was invisible until something new looked at it, and each would have been
expensive later.

- **`DirectPairKey` joined two ids with a literal NUL.** Invisible in the source and harmless in a
  binary file on one phone; PostgreSQL cannot store a 0x00 byte in a text column, so the first
  attempt to persist a direct conversation failed outright. The separator is now a space, and a key
  written before Phase 16 is translated on read rather than refused.
- **`conversations.created_by` cascaded** in the first draft of V011, so deleting the person who
  opened a circle's conversation would have deleted every message anybody had sent in it.
- **`circles.created_by` was `ON DELETE RESTRICT`**, older than this phase, and made account deletion
  impossible for every real user.
- **Circle membership changes did not reconcile conversation membership until somebody opened the
  conversation**, so a person who left and rejoined kept their original join-forward boundary and
  would have been handed everything said while they were away.
- **The first drain filtered on `isOpen`**, which means "a send in flight" and excludes `Failed` — and
  a message typed with no network is precisely a `Failed` one, so the drain found nothing at all.
- **The safety screens' own copy became untrue halfway through this phase.** Checkpoint E bound a
  gateway; the sentence saying no gateway existed was a `const` four checkpoints old. Nothing failed,
  because no test asserts what a screen promises about the build it is running in. One now does.
- **Fixing that copy then renamed the two banner titles carrying it, and seven device tests pin those
  titles.** The first hardware run of the gate was 144 tests, 8 failed, all in `SafetyFlowTest`. The
  behaviour was right and only the wording had moved, so the titles went back rather than the
  assertions being edited: renaming copy *is* a behaviour change when a test pins it, and "for now"
  and "yet" are true in the only place they now render. Recorded because it is the ordinary way a
  correct fix breaks something — a side effect nobody chose, invisible to every JVM suite.

## Alternatives rejected

- **Reusing `PlannerOutbox` for message sends.** It collapses by key; two messages are two intents.
- **Server-generated message ids on the wire.** Every phone would have to learn a second name for
  something it already named, for no gain.
- **Six sequence columns instead of a change log.** Correct but fiddly: each read needs its own limit,
  and a truncated page has to reconcile cursors across kinds without skipping anything.
- **Putting message bodies in realtime frames or push payloads.** Lower latency, and it makes every
  transport a disclosure surface and every permission decision conditional on the transport.
- **Inferring `Delivered` from FCM, a socket write or a notification being opened.** None of them is
  evidence that a person received a message.
- **Dropping messages on a timer.** A conversation is the history people keep.
- **A geofence or a second scheduler for safety deadlines.** The existing maintenance pass is the
  right cadence for a deadline measured in tens of minutes.

## What is deliberately deferred

End-to-end encryption (and no claim of it), media of any kind, voice and video, typing indicators,
presence, disappearing-message cryptography, public profiles, user search, autonomous safety
escalation, emergency dispatch, AI anything, and any second location collector, realtime transport
or notification pipeline.

## Findings, 2026-10-31 — sync on a fresh install

A cross-app test (the debug app and the shrunk `releaseCheck` app, one account, one phone) found that
messaging sync worked for sending and for changes in conversations a phone already held, but **not
for a phone that starts empty** — a fresh install, a reinstall, a sign-in after sign-out, a second
device. Four defects, all in the existing path, all fixed without a new mechanism:

1. **Conversations were never adopted.** `pull` listed the account's conversations and paged their
   history; `ingest` then skipped every change for a conversation the phone did not already hold. The
   batch now carries the listing (`RemoteBatch.conversations`) and `ingest` adopts unknown ones under
   the server's id, with the server's membership intervals (so the join-forward boundary uses the
   server's dates). Adopting raises no "conversation started" event.
2. **Own messages from elsewhere were dropped.** A message by this account that the phone did not hold
   was ignored instead of shown; it is now history, `Sent`, with no "received" event.
3. **The cursor skipped what was dropped.** Positions advanced even for conversations `ingest` passed
   over, so their history was never fetched again. The cursor now advances only when every listed
   conversation including this account is held; re-reading is safe because message ids dedupe.
4. **Nothing pulled on open.** Pulls ran only on a realtime nudge (somebody else sending). Opening
   Messages now pulls, and a send that failed only because the server was unreachable is offered again
   after a successful pull, within the retry policy. Refusals stay failed.

Also: the Messages screen said "Messages stay on this device until messaging sync is available" on
every build, because `remoteConnected` was hard-coded `false`. It now reflects whether a gateway is
bound. Verified on the phone: a message sent from the debug app reached the server, appeared in the
`releaseCheck` app with all earlier history, a reply from `releaseCheck` appeared in the debug app,
and both survived killing and restarting both apps.

Offline queueing, verified on the phone the same day: a message written in the debug app while the
server was stopped showed "Couldn't send · messaging couldn't be reached". With the resend-after-pull
build installed and the server running, opening Messages sent it; `infra/local/messages-on-server.mjs`
then showed all three test messages in the circle conversation on the server, and the shrunk
`releaseCheck` app received the third. A resend happens on the next successful pull (opening Messages,
or a realtime nudge), not the instant the network returns.

Upgrade note for test installs only: a phone that ran the earlier build may hold a cursor that already
moved past history it never adopted. Signing out and in resets it. No released build had the defect.
