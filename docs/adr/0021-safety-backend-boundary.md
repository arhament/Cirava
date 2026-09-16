# ADR 0021 — The safety backend boundary, persistence and retention

**Status:** Accepted (implemented in Phase 8)
**Date:** 2026-09-16

## Context

The point of a check-in is that *someone else* is told. Cirava has no server and no
push. The temptation is to make the local demo look complete — a timer standing in
for a server, a hard-coded recipient, a "your family has been notified" line. Every
one of those would be a lie the product could not later take back.

## Decision

1. **Nothing on this phone simulates another phone.** `SafetySyncGateway` is the
   interface a backend fills in (`publish(alert, recipients) → per-person status`).
   It has **no implementation and no binding**. Until it exists every audience
   delivery is `DeliveryStatus.AwaitingRemoteCapability`, and every surface that
   implies an audience says: *"Alerts are recorded on this phone. Cirava can't yet
   deliver them to anyone else's phone — if you need someone now, tell them
   directly."* `Sent`, `Delivered` and `Failed` exist in the enum as the gateway's
   vocabulary and are set by nothing today.
2. **What the local pipeline truthfully does.** Events flow through the Phase 7
   pipeline exactly as circle events do: the *signed-in person on this device* is the
   only recipient it can address. In production, with one account per phone, that
   means the subject's own notices (their deadline passed; someone acknowledged). In
   tests, a second local account through the real services exercises the audience
   path against the real `NotificationManager` — the same technique Phase 7 used, and
   the same honesty: the repository is local, and the tests say so.
3. **Persistence.** `KeystoreSafetyRepository` keeps sessions and alerts as one
   AES-256-GCM record under its own Keystore alias (`cirava.safety.v1`) with a
   versioned hand-rolled codec (`StoredSafetyCodec`), atomic writes, and fail-closed
   corruption handling — the ADR 0015 shape. A check-in must survive process death for
   its deadline to be found later; the note (the only free text) is encrypted at rest.
4. **Minimum retention.** `SafetyRetentionPolicy` (INITIAL DEFAULTS: ended records
   kept 7 days, at most 50 records) is applied on every load and write; a session an
   open alert refers to is kept while the alert is. There is no safety history and no
   export; the store cannot grow into one.
5. **Events are not persisted.** `SafetyEvent` is the live audit stream for the
   notification pipeline; the durable audit log is a backend responsibility.

## What the backend must provide (not faked here)

| Capability | Why it cannot be local |
|---|---|
| Delivering an alert to the audience's phones | Remote push and persistence |
| Acknowledgements from other phones | Multi-device synchronisation |
| A deadline noticed while every phone is off | Server timestamp authority |
| Sent / Delivered / Failed per recipient | Only the carrier knows |
| An audit log that outlives the phone | Remote persistence |

## Consequences

- `SafetyServiceTest` asserts every audience delivery is `AwaitingRemoteCapability`;
  `NotificationContractsTest` asserts the words never claim more.
- Introducing the gateway later changes `SafetyService` (publish after save) and
  nothing above it.
