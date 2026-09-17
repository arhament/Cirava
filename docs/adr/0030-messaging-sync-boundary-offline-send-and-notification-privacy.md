# ADR 0030 — Messaging sync boundary: offline send, honest delivery states, ordering and notification privacy

**Status:** Accepted (implemented in Phase 10)
**Date:** 2026-09-17

## Context

There is no backend. Every earlier phase drew the same line (`LocationSyncGateway`,
`SafetySyncGateway`, `DrivingSyncGateway`: interfaces only, never bound). Messaging is
the feature where faking that line would be most tempting — a "Sent" tick is one
boolean away — and most dishonest: a person who believes a message reached their
family when it never left the phone has been lied to about safety. The phase therefore
builds everything that can be true on one phone and every contract a backend will
need, and nothing that pretends.

## Decision

1. **Delivery states are facts about acknowledgements**, never inferences:
   `LocalPending` (persisted, not yet offered) → `AwaitingRemote` (offered, no
   gateway or no answer) → `Sent(at)` (the backend accepted it) → `Delivered(at)`
   (the backend reports it reached others) | `Failed(reason, at)`. **With no gateway
   bound, every send rests at `AwaitingRemote`, shown as "Waiting to send".** The words
   "Sent" and "Delivered" appear only after a real `SyncAck`. The list carries
   "Messages stay on this device until messaging sync is available." while no remote
   is connected.
2. **Offline-first send.** Validate (`MessagePolicy`: normalized, non-blank, ≤ 2 000
   code points; controls and bidi overrides dropped, every script and emoji sequence
   kept) → authorize (ADR 0028) → persist as `LocalPending` with a stable
   `operationId` → offer to the gateway if bound. Nothing is lost if the process dies
   between the two.
3. **Retries are bounded and manual.** `RetryPolicy` allows 5 attempts of a
   retryable failure (`Unavailable`, `RateLimited`, `NoRemote`), only from the
   foreground on the person's tap; `Rejected`, `Unauthorized` and
   `ConversationUnavailable` are final. The operation id is reused on retry, so the
   backend can answer `Duplicate` and the phone settles the message instead of
   sending twice. No WorkManager, no alarm, no background retry loop (ADR 0011/0024).
4. **The gateway contract** (`MessagingSyncGateway`: `send(SendOperation)`,
   `pull(cursor)`, `acknowledge`; `RemoteMessagingDelivery.batches()`) is defined and
   **unbound** through Dagger `@BindsOptionalOf`. The service treats an absent gateway
   as "nowhere to send" and never substitutes a fake. Follow-ups — edit, delete for
   everyone, react, read receipt — are `PendingOperation`s in the conversation's
   outbox with the same states; the UI says "Removed here now. Other phones will be
   told when messaging sync is available."
5. **Ingestion is the only source of other people's messages** and the only producer
   of the `MessageReceived` event. A batch is applied in server-sequence order; each
   change is re-authorized (ADR 0028), deduplicated by message id, held to the
   membership interval (ADR 0027), and trusted for nothing it does not carry. Own
   sends are settled by their operation id. The cursor advances only after the batch.
6. **Ordering.** Local sequence per conversation is the display order and the read
   cursor; server sequence and server timestamps are stored alongside for a backend
   to reorder once it is the authority. Read state is monotonic by local sequence and
   a read receipt is queued only when the person turned "Share read receipts" on
   (off by default; deferred item E built as an opt-in, not a default).
7. **Notifications are the fact and the place, never the words.** `MessageReceived`
   rides the Phase 7 pipeline as `EventCategory.Messaging`, routine priority, General
   channel, `messagingEnabled` switch (preferences codec v4, upgraded in place from
   v1–v3). Private text "New message · In Family." or "In a private conversation."; lock
   screen "New Cirava message"; group summary "3 new messages in Family" — counts only.
   Never the body, never the sender, never a message id. Decision order for a
   message: switch → **conversation muted** → dedup → **conversation open on screen in
   the foreground** → foreground → urgent → quiet → group budget. A tapped target
   `OpenConversation` is re-authorized at tap time.
8. **Not built, and said so.** No backend, no push (FCM), no WebSockets, no
   end-to-end encryption or key exchange (would be invented crypto without a server to
   distribute keys), no media, no presence or typing, no display names (labels are
   local to the phone and never shared), no search. Each is a `REQUIRE BACKEND` or a
   later platform decision, listed in PRODUCT.md.

## Consequences

- A person can never be told a message reached anyone when it did not.
- Everything a backend needs to be truthful later — ids, operation ids, cursors,
  server sequences, acks, rejections — exists and is tested against a deterministic
  fake gateway in JVM tests only; production binds nothing.
- A message's body appears in exactly two places: the encrypted conversation record
  and the conversation screen. Not in the index, not in a notification, not in a log.
