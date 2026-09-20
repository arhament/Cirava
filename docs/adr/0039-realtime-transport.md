# ADR 0039 — Realtime transport: WebSocket, snapshot-first, polling where a connection is billed

**Status:** Accepted (implemented in Phase 12)
**Date:** 2026-09-20

## Context

A viewer with the map open wants a member's new point without waiting for a poll. The
candidates were WebSocket and SSE over Ktor; the constraints were Android reliability,
reconnection, proxies, the modular monolith, and the roadmap's free-first rule — on
request-billed Cloud Run every open connection is a request for its whole life, and
the free allowance (180 000 vCPU-seconds a month) is about fifty connection-hours.

## Decision

1. **WebSocket, on `/v1/realtime`.** Ktor's `ktor-server-websockets` on the server,
   OkHttp's own WebSocket on the phone (the engine the app already uses). The access
   token travels in the first frame, never in the URL a proxy would log. A connection
   belongs to a session and a device; one per session — a second replaces the first and
   tells it so. SSE was rejected: subscribe/unsubscribe as circles change wants a back
   channel, and Ktor's SSE support is the younger one.
2. **Subscriptions are server-validated and fan-out is server-filtered.** A client may
   subscribe only to a circle it may view (the snapshot's own authorisation gate); a
   refused subscription is audited. When a point is accepted, `LocationService.publish`
   returns, per circle, the recipients the evaluator found entitled *now*, and
   `RealtimeHub` delivers only to those recipients' connections that follow that circle.
   Nothing is broadcast; nothing is filtered on the phone.
3. **Redis pub/sub is the bridge between instances, never a record.** A publish taken by
   instance B reaches a viewer on instance A through one channel; a frame missed while
   an instance was between subscriptions is repaired by the phone's next snapshot.
   PostgreSQL and the outbox remain the durable record of consent changes.
4. **Snapshot first, always.** The phone's sequence is: snapshot → render → subscribe →
   apply newer events, and after every reconnect: snapshot again. Events carry
   `capturedAt`, `serverReceivedAt` and `deviceSeq`; the phone's cache applies an event
   only if newer (the same monotonic rule as the server), so out-of-order or duplicated
   frames never move a marker back or twice. A `visibility: Ended` frame drops a member
   at once and blocks any location frame already in flight until a snapshot re-includes
   them.
5. **Reconnect with bounded backoff.** 1 s → 60 s doubling, reset after a connection
   held 30 s; the server's `Closing(SessionEnded | Unauthorized)` ends the loop until the
   session changes. Ping/pong every 30 s at the transport level; a dead connection is
   timed out at 60 s.
6. **Polling is a mode, not a fallback.** The server says in `/v1/meta` whether it runs
   `websocket` or `poll` (`CIRAVA_REALTIME_MODE`). In poll mode the phone re-reads each
   followed circle's snapshot every 10 s while the app is in front, with `If-None-Match`,
   so an unchanged picture costs a 304. The LAN backend and any always-on deployment run
   `websocket`; the free-tier Cloud Run environment is configured `poll` in Terraform
   until the product affords an always-on instance. The §181 proof (real provider →
   real backend → real fan-out → authorised device B) runs against `websocket` on the
   LAN and is `LocationCloudDeviceTest`.
7. **Bounds:** 20 subscriptions per connection, 1 connection per session, 8 KiB frames,
   a 256-frame outbound queue per connection with drops counted — never a queue that grows.

## Consequences

- Phase 12's "live" is defined: an event delivered over an open WebSocket, or a poll
  answered within its interval, presented with freshness measured from capture.
- Phase 15 (messaging sync) reuses `/v1/realtime`'s session, frames and hub.
