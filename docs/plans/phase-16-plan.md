# Phase 16 plan — messaging sync and the safety gateway

**Status:** plan, written before any Phase 16 code
**HEAD at audit:** `c3b122e` (Phase 15 gate), working tree clean, branch `master`, no remote
**Next migration:** V011 · **Next ADR:** 0045

---

## 0. The headline finding

**Phase 10 was built for this phase.** The messaging domain does not need a synchronisation model
designed for it; it already has one, written in ADR 0027–0030 and left deliberately unbound. The
audit found, already present and already tested:

| Already exists | Where |
|---|---|
| `MessageId` client-generated, stable, *"a backend may add its own id beside it, never instead"* | `shared/…/messaging/Message.kt` |
| `OperationId` — *"A retry reuses the same id, so a backend that receives it twice applies it once"* | same |
| `serverSequence: Long?`, `serverCreatedAt: Instant?` — *"when both exist, `serverSequence` is the canonical order"* | same |
| `DeliveryState.Sent` / `Delivered` — *"Only ever set from a real acknowledgement"* | same |
| `revision: Int` + `editedAt` for edit concurrency | same |
| `MessagingSyncCursor` — *"Opaque to the client; the backend defines it"* | `MessagingRecord.kt` |
| `RemoteReadReceipt(accountId, upToSequence, at)` — the sequence model | same |
| `ConversationRecord.outbox: List<PendingOperation>` (Edit / DeleteForEveryone / React / ReadReceipt) | same |
| `hidden: Set<MessageId>` — delete-for-me, *"a presentation fact about **this** account"* | same |
| `MessagingSyncGateway.send / pull(cursor) / acknowledge(messageIds)` | `MessagingSyncGateway.kt` |
| `RemoteChange.{NewMessage, Edited, Deleted, Reacted, Read, DeliveredToOthers}` | same |
| `MessagingService.pull()` and `ingest(batch)` — full, authorised, dedup-by-id, cursor-persisting | `service/MessagingService.kt` |
| `ConversationMembership.covers(createdAt)` — join-forward | `Conversation.kt` |
| `DirectPairKey` — order-free, *"an index only"* | same |
| Five messaging `Action`s, `Basis.ConversationMember`, conversation denial reasons | `permission/Permission.kt` |
| `SafetySyncGateway.publish(alert, recipients): Map<AccountId, DeliveryStatus>` | `safety/SafetySyncGateway.kt` |
| `SafetyAlert` with `deliveries`, `acknowledgements`, and **no position** | `shared/…/safety/SafetyAlert.kt` |

Phase 16 is therefore **mostly the server side plus the bindings**, not a redesign. The plan below
is honest about the handful of places where that is *not* true.

---

## 1. Current messaging architecture

```
UI (ConversationsScreen, ConversationDetailScreen, …)
  ↓ MessagingHost
MessagingViewModel
  ↓
MessagingService            ← one mutex, all authorisation, reconciliation, ingest
  ├─ MessagingRepository    ← KeystoreMessagingRepository: index file + one file per conversation
  ├─ CircleRepository       ← circle membership, for reconciliation
  ├─ PermissionEvaluator    ← the shared evaluator, on ConversationResource
  ├─ Optional<MessagingSyncGateway>      ← EMPTY on this build
  └─ Optional<RemoteMessagingDelivery>   ← EMPTY on this build
```

`MessagingModule` binds both remote boundaries with `@BindsOptionalOf` and nothing else, so
`gateway.orElse(null)` is always null: every send rests at `AwaitingRemote` and says so. Its
comment (*"there is no backend"*) is **stale** — a backend has existed since Phase 11 — and is
corrected in Checkpoint C rather than left to mislead.

## 2. The exact local/server boundary today

| Concern | Today | After Phase 16 |
|---|---|---|
| Message identity | client `MessageId`, client `OperationId` | unchanged — the server stores both and keys idempotency on `(conversation, operationId)` |
| Ordering | `localSequence`, per device, assigned on insert | `server_sequence` per conversation is canonical; `localSequence` stays as the local render order |
| Message durability | encrypted local file only | server `messages` table is the authority; the local file becomes a bounded cache |
| Conversation existence | the local index is *"the authority for which conversations exist"* | the server is the authority; the local index becomes a cache of it |
| Membership | reconciled from the local `CircleRepository` | reconciled from the server; the client's copy is never trusted by the server |
| Read position | `lastReadSequence` (local sequence) | local stays local; the *wire* uses `MessageId` (as `PendingOperation.ReadReceipt` and `RemoteChange.Read` already do), so no local/server sequence can ever be compared by mistake |
| Delivery | never past `AwaitingRemote` | `Sent` on real 2xx; `Delivered` only from `acknowledge` |

## 3. Reusable sync primitives that already exist

- **`IdempotencyStore`** (`claim` / `complete` / `release`, 24 h retention) and the
  `call.idempotently { }` helper, plus `Throwable.isUniqueViolation()`. No second mechanism.
- **`OutboxWriter.append(tx, aggregateType, aggregateId, eventType, payloadJson)`** — durable
  events in the sending transaction, with `OutboxDispatcher` + backoff and an inline nudge.
- **`RealtimeHub`** with per-connection subscriptions **and** `byAccount` (*"wake every device of
  this person is one lookup"*), a Redis bridge, and per-frame delivery counters.
- **`PushFanOut` → `FcmPushSender`** with `PushWakeUp(eventId, targetType, targetId)`.
- **`RateLimitPolicy`** on Redis, one named policy per route family.
- **`CircleAuthority.context(tx, circle, subject, target, now, trip, gathering)`** — builds an
  `AuthorizationContext` from real rows.
- **Flyway** V001–V010 with the house conventions: purpose comment, CHECKs, partial indexes.

**What does *not* exist and must not be claimed as reuse:** there is **no cursor-based sync
endpoint anywhere**. Location and planner reads are window queries (`from`/`to`). The messaging
sync cursor is genuinely new (§11).

## 4. Current messaging persistence

`KeystoreMessagingRepository`: AES-256-GCM under a device-bound Keystore key, one index file plus
one file per conversation, atomic writes, fail-closed on corruption, owner-bound, retention applied
on load and on every write. The index is the authority for which conversations exist; an orphan
conversation file is removed, a missing file is "no cached messages" rather than corruption.
`MessagingRetentionPolicy` bounds it to 200 messages per conversation and 2000 total — already
described as *"a window, never the archive"*, which is exactly the role Phase 16 assigns it.

## 5. Current realtime / FCM pipeline

WebSocket `/v1/realtime` → `RealtimeHub`; frames are `Location`, `Visibility`, `Trip`,
`TripEnded`, `Planner`; Redis bridges them between instances. Outbox events drive `PushFanOut`,
which maps an event to a recipient set and sends `PushWakeUp` through FCM.

**Two real gaps, both genuinely new work:**

1. **`deliverLocal` requires the recipient to be subscribed to a `circleId`.** A Direct
   conversation has no circle, so no existing path can reach it.
2. **`PushFanOut.plan` handles only `aggregateType` `Circle` and `Invitation`** and returns null
   for everything else — so there is no FCM wake-up for planner or trip events today, and none for
   messages without new code.

## 6. Current safety architecture

`SafetyService` over `SafetyRepository` (encrypted, retention-bounded), with `SafetySession`
(check-in / journey), `SafetyAlert` (missed check-in / help requested), acknowledgement by the
audience, resolution by the subject, and `DeliveryStatus` per audience member defaulting to
`AwaitingRemoteCapability`. Six safety `Action`s, `Resource.SafetyResource(circleId, subject)`,
`Basis.SafetySubject` / `SafetyAudience`. **`SafetyAlert` carries no position** — *"Identifiers,
times and states only"* — which is the rule §29 asks for, already held.

## 7. Current `SafetySyncGateway`

One method: `publish(alert, recipients): Map<AccountId, DeliveryStatus>`. Unbound. It is a
*delivery* boundary, not a sync boundary — it can carry an alert out and report per-person status,
but it cannot bring an acknowledgement back, fetch an alert, or synchronise a `SafetySession`.
**This boundary is too narrow for the Definition of Done** (§69 requires acknowledgement
synchronisation and reconnect catch-up), so it is the one interface Phase 16 *extends* rather than
merely implements — documented as a deliberate change, with the reason.

## 8. Current authorization actions, and the problem to fix

Messaging: `ViewConversation`, `SendMessage`, `EditOwnMessage`, `DeleteOwnMessage`,
`ReactToMessage`. Safety: `StartSafetySession`, `CompleteSafetySession`, `CancelSafetySession`,
`ViewSafety`, `AcknowledgeSafetyAlert`, `ResolveSafetyAlert`. `AuthorizationGolden` holds 15
conversation cases and ~10 safety cases.

**`CircleAuthorityParityTest` skips every one of them.** Line 83:

```kotlin
if (c.resource is Resource.ConversationResource || c.resource is Resource.SafetyResource) return false
```

This is the same shape-skip the Phase 15 prompt warned about — honest today (the skip test asserts
*which* cases are excluded, and there is no server storage to replay against) but it means **no
messaging or safety rule has ever been proven against real rows.** Removing that line, and making
the cases pass against persisted data, is a headline deliverable and the first thing Checkpoint B
and Checkpoint E must each earn.

`CircleAuthority.context` also has no `conversation` / `conversationMembership` and no safety
inputs, so it needs extending for both.

## 9. Current retention / deletion model

Local: 200 per conversation, 2000 total, terminal memberships purged. Server: accounts have a
deletion grace then `AccountRepository.delete` with an `AccountDeleted` outbox event; trips are
dropped an hour after they end; cancelled gatherings are dropped after their window. Phase 16 must
define server-side messaging retention explicitly — the audit found no default that would apply.

## 10. Proposed server schema (V011, V012)

**V011 — conversations and messages**

```
conversations        id, kind, circle_id?, direct_pair_key?, created_by, created_at,
                     lifecycle, closed_at?, last_sequence
conversation_members conversation_id, account_id, state, joined_at, left_at?, last_read_message_id?
messages             id, conversation_id, sender_id, client_message_id, operation_id,
                     server_sequence, body, created_at, revision, edited_at?,
                     deleted_at?, deleted_by?
message_reactions    message_id, account_id, emoji, created_at
message_deliveries   message_id, account_id, acknowledged_at
```

Constraints that carry a decision rather than tidiness:

- `UNIQUE (conversation_id, client_message_id)` — idempotency in the database, not only in the
  service. A retry hits a unique violation and is answered with the existing row.
- `UNIQUE (conversation_id, server_sequence)` and `last_sequence` on the conversation, bumped
  under `SELECT … FOR UPDATE`, so ordering is server-assigned and gap-free per conversation.
- `UNIQUE (direct_pair_key)` **in the database** (§40), so two devices creating the same Direct
  conversation concurrently cannot both win.
- `CHECK ((kind = 'Circle') = (circle_id IS NOT NULL))` and the same for `direct_pair_key`,
  mirroring the domain's own `require`.
- `UNIQUE (message_id, account_id)` on reactions — one reaction per person, as the domain says.
- Indexes: `(conversation_id, server_sequence)`, `(conversation_id, created_at)`,
  `(account_id, conversation_id)` on members, `(message_id, account_id)` on deliveries. Nothing
  speculative.

**No `message_reads` table.** The read position is one nullable column on
`conversation_members` — the sequence-based model §15 asks for, without the
O(messages × members) table §15 warns against.

**V012 — safety** (`safety_sessions`, `safety_alerts`, `safety_acknowledgements`,
`safety_deliveries`), created only for what Checkpoint E actually synchronises, and with **no
coordinate column anywhere**, matching the domain.

## 11. Proposed sync / cursor protocol

```
GET /v1/conversations/{id}/sync?after=<cursor>&limit=<n≤200>
  → { changes: [...], nextCursor: "<opaque>", hasMore: bool }
```

The cursor is the conversation's `server_sequence`, base64-wrapped so it stays opaque to the
client exactly as `MessagingSyncCursor` promises. Bounded limit, continuation cursor only when
more exists, and `changes` is the existing `RemoteChange` vocabulary — nothing new on the client.

A second, account-level `GET /v1/conversations?after=<cursor>` lists conversations the caller may
see, for first sign-in and for "a conversation I did not know about".

Edits, deletions, reactions and read positions **allocate a sequence too**, so one cursor covers
every kind of change and a client that missed a realtime frame recovers by the same path.

## 12. Delivery and read semantics

- `Sent` ⇐ the server durably accepted the message. Nothing else sets it.
- `Delivered` ⇐ a recipient device called `POST /v1/messages/acknowledge` with that message id.
  The gateway already declares `acknowledge(messageIds)` and `RemoteChange.DeliveredToOthers`, so
  this is implementable honestly and **will be implemented**. FCM acceptance, an outbox row and a
  published WebSocket frame set nothing.
- Read receipts stay **opt-in** (`MessagingPreferences.shareReadReceipts`, default off) and travel
  as a `MessageId`, never a sequence.
- Unread is derived: `conversation.last_sequence` versus the member's read position. No counter.

## 13. Offline queue integration — and one deliberate divergence

**Messaging keeps its own queue and does *not* use `PlannerOutbox`.** The prompt asks to reuse
Phase 15's encrypted queue; the audit says that would be wrong, for a reason the prompt itself
gives in §25:

- `PlannerOutbox` **collapses by key**, which is right for "mark read" and catastrophic for sends.
  Two messages must never become one intent.
- Messaging's queue already exists and is *already* what §24 asks for: encrypted at rest (same
  Keystore record format), versioned fail-closed codec, bounded by retention, ordered by
  `localSequence`, and idempotent on replay through `OperationId`.
- Sends are queued as **the message itself** in `AwaitingRemote` / `Failed`; follow-ups
  (edit, delete-for-everyone, react, read) are queued in `ConversationRecord.outbox`.

What is genuinely missing: **nothing drains it automatically.** `retry` is explicit and
foreground-only. Checkpoint C adds a drain triggered by the session becoming usable and by the
realtime socket connecting — oldest first, bounded, idempotent — which is what makes §61's
"network restored → message uploads once" true rather than aspirational.

Read-position operations *may* collapse to the latest; sends never may. That distinction gets its
own test.

## 14. Safety gateway boundary

```
SafetyService → SafetySyncGateway (extended) → BackendSafetySyncGateway → /v1/safety/*
                                                     ↓
                                        safety_sessions / safety_alerts
                                                     ↓
                                        outbox → RealtimeHub + PushFanOut
```

`publish` is kept for compatibility and joined by `pull`/`acknowledge` equivalents so an
acknowledgement made on another phone reaches the subject. **No second `SafetyService`**, no
escalation engine, no automatic calls, no coordinates. Safety events are *not* inserted into
`messages`: if a safety notice ever needs to appear in a conversation it will be modelled as its
own typed artefact, and this phase does not do it.

## 15. Migration plan

V011 (conversations, messages, reactions, deliveries) and V012 (safety), each with the house
comment style, and `MigrationsTest`'s pin updated deliberately in the same commit. Restore drill
re-run at Checkpoint F. No existing migration is edited.

## 16. Test plan

- **shared**: ordering, delivery-state transitions, edit revisions, delete semantics, reaction
  idempotency, read positions, join-forward, safety state transitions and audience rules; every
  new authorization case added to `AuthorizationGolden`.
- **app JVM**: reconciliation of local pending against server canonical, queue drain, retry,
  unread derivation, cursor recovery, ViewModel and UI state, offline behaviour.
- **backend**: migrations, conversation and message CRUD, membership, idempotent send under
  concurrent retry, two-device simultaneous send ordering, edit conflict, delete-for-everyone,
  reactions, read state, pagination boundaries, sync recovery, outbox, rate limits, account
  deletion, circle membership change, safety sync and safety authorization — **plus
  `CircleAuthorityParityTest` with the conversation and safety skip removed.**
- **device**: two accounts on two transports where hardware allows; offline gate; realtime
  reconnect gate. Every device run against the mail sink — `RequireMailSink` now enforces it.

## 17. Classification

**Reusable as-is** — `IdempotencyStore`; `OutboxWriter` / `OutboxDispatcher`; `RateLimitPolicy`;
Flyway conventions; `PermissionEvaluator` and all five messaging + six safety actions;
`MessagingSyncGateway` / `RemoteMessagingDelivery` interfaces; `RemoteChange` vocabulary;
`MessagingService.pull` / `ingest`; `KeystoreMessagingRepository`; `MessagingRetentionPolicy`;
`DirectPairKey`; `ConversationMembership.covers`; `hidden` as delete-for-me; message/draft
`toString` redaction; `NotificationTargetResolver`'s re-authorisation of stale targets;
`SafetyAlert`'s no-position rule.

**Extend** — `RealtimeHub` (account-addressed delivery + a Redis bridge variant not keyed by
circle); `PushFanOut` (a `Conversation` aggregate and a non-circle recipient derivation);
`PushKeys` (a conversation target type); `CircleAuthority.context` (conversation, conversation
membership, safety inputs); `SafetySyncGateway` (pull and acknowledge); `MessagingHost` (load
older); `MessagingModule` (bind the real gateway, correct the stale "no backend" comment).

**Replace** — nothing. No existing messaging or safety type is replaced.

**Genuinely new** — server `conversations` / `conversation_members` / `messages` /
`message_reactions` / `message_deliveries` (V011) and the safety tables (V012); `ConversationStore`
/ `MessagingService` (backend) / `MessagingRoutes`; the cursor sync endpoint and its contracts;
`BackendMessagingSyncGateway` and `BackendSafetySyncGateway`; the automatic queue drain; server
safety storage and routes; parity replay for conversation and safety cases.

**Deliberately deferred** — E2EE (and no claim of it); media, voice, video; typing indicators;
presence; disappearing-message cryptography; public profiles or user search; autonomous safety
escalation; AI anything; any new location collector, realtime transport or notification pipeline.

## 18. Checkpoints

- **A** — shared/server messaging domain additions, authorization context, ordering and delivery
  semantics, golden cases.
- **B** — V011, conversations/messages/membership, APIs, idempotency, **parity skip removed for
  conversations**.
- **C** — Android binding, reconciliation, queue drain, stale-comment correction.
- **D** — realtime + FCM + unread/read + edit/delete/reaction synchronisation, pagination UI.
- **E** — safety gateway, V012, server safety authority, **parity skip removed for safety**.
- **F** — offline/reconnect, deletion and membership semantics, retention, rate limits, security
  hardening, restore drill.
- **G** — two-device gate, safety gate, offline gate, realtime gate, full test gate, privacy
  audit, ADR 0045 and the documentation, milestone commit.

## 19. Risks named up front

1. **Direct conversations have no circle**, and every realtime and push path is circle-keyed.
   Addressed by account-addressed delivery, which the hub's `byAccount` map already makes cheap —
   but it is the one place where the existing architecture genuinely does not reach.
2. **The local index is currently the authority for which conversations exist.** Inverting that
   without wiping anybody's cache is the delicate part of Checkpoint C; the rule will be that a
   server conversation is added and a local-only conversation is kept, never silently deleted.
3. **`localSequence` is per device.** Nothing may compare it across devices; the wire already uses
   message ids for read positions, and that must not regress.
4. **Memory and machine limits.** Docker, the backend and Gradle cannot all run comfortably in
   8 GB; backend suites and Android builds run separately, as in Phases 14–15.
