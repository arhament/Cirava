# ADR 0035 — Transactional outbox and event dispatch

**Status:** Accepted (implemented in Phase 11b; first consumer in 11d/11e)
**Date:** 2026-09-18

## Context

The product's honesty rules (ADR 0030: "Sent"/"Delivered" only on real
acknowledgement; ADR 0017: a notification carries no content, the phone fetches the
fact) need the server to promise one thing about every state change:
if it happened, the phones that should learn of it will, and if it did not happen,
nothing is announced. Publishing to a broker or pushing to FCM from inside a request
handler cannot promise either — the commit can succeed and the publish fail, or the
publish succeed and the commit roll back.

## Decision

1. **The event is part of the transaction.** `OutboxWriter.append(tx, aggregateType,
   aggregateId, eventType, payloadJson)` inserts into `outbox_events` on the caller's
   transaction. The circle is created and `CircleCreated` is recorded in one commit or
   neither is. There is no other way to emit a domain event from the backend.
2. **Payloads carry identifiers, never content.** `{"invitationId": …}`, bounded at
   8 KiB by the writer and by the column. A push payload built from an event (11e)
   carries `eventId`, `targetType`, `targetId` and nothing else; the phone fetches the
   fact over an authenticated call. No message body, position, name or email is ever
   in an outbox row or a push.
3. **Delivery is at-least-once with a lease, so sinks are idempotent by event id.**
   `OutboxDispatcher.dispatchOnce()` claims pending rows in creation order with
   `FOR UPDATE SKIP LOCKED`, and in the same claim transaction increments `attempts`
   and moves `available_at` out by a 30 s lease — so several dispatchers (or several
   instances) never deliver the same row concurrently, and a process that dies
   mid-delivery leaves a row that becomes visible again when the lease expires. A
   successful `sink.dispatch(event)` marks the row `dispatched` with the server's
   time.
4. **Bounded, backed-off retries; nothing is dropped silently.** A failing dispatch
   records the reason (class and the first 200 characters of the message) and
   reschedules at 2, 4, 8 … seconds, capped at ten minutes. At `maxAttempts`
   (8 in production, 3 in tests) the row becomes `failed` — a dead letter for a person
   to inspect and requeue — and the `cirava.outbox.dead_lettered` counter and an ERROR
   log line say so. Dead letters are never retried automatically.
5. **Redis is not on this path.** Cross-instance wake-ups may use Redis pub/sub later
   as an optimisation; the durable path is always PostgreSQL → dispatcher → sink, and
   a lost pub/sub message costs at most one poll interval (1 s in production).
6. **Until 11e the sink is the log.** The production module binds a sink that
   acknowledges each event into the structured log by id and type; 11e replaces it
   with the FCM sender behind the same `OutboxSink` interface. Tests bind any sink
   they like.

## Consequences

- Every 11d write path (circle created, invitation created/accepted, member joined/
  removed, role changed, ownership transferred, circle dissolved) appends its event
  inside its transaction; the reviewer can check a handler for exactly one `append`
  per state change.
- A sink that is not idempotent by `OutboxEvent.id` is a bug: after a crash between
  dispatch and the `dispatched` update, the same event is delivered again after the
  lease. FCM sends are idempotent enough (a duplicate wake-up makes the phone fetch the
  same fact twice); anything that is not must record the event id it handled.
- `outbox_events` grows by one row per state change; dispatched rows are retained
  for audit in 11b and a retention policy (delete dispatched rows older than N days)
  is added with the first table that needs it, as a migration.
