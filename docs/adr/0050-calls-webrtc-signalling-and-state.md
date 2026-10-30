# ADR 0050 — Calls: peer-to-peer WebRTC, REST signalling, honest call state

**Status:** Accepted (Phase 20). Relay (TURN) is implemented as configuration and **off** until the
owner provides a TURN service; without it a call connects only when the two phones can reach each
other directly.
**Date:** 2026-10-30

## Context

Phase 20 asks for voice and video calls with signalling over Cirava's own gateway, call state and
push, call history, and no recording without consent — and the recovery directive forbids a calling
screen that claims to carry sound or picture when it does not.

## Decision

1. **One-to-one, inside a direct conversation.** A call belongs to a direct conversation with exactly
   two active members, and may be placed by whoever may `SendMessage` in it — the evaluator's existing
   answer, so the relationship that lets two people write is the one that lets them talk, with no
   second rule. Group calls are out: more than two phones needs a media server, which is a provider
   and cost decision of its own.
2. **Media is peer to peer, end to end.** WebRTC between the two phones, encrypted with DTLS-SRTP by
   the phones. The server never receives a media packet, so it cannot record one. Cirava has **no
   recording feature at all**, which is the simplest way to never record without consent.
3. **Signalling is four REST calls, not trickle.** Each phone gathers its ICE candidates first (bounded
   at 5 s) and sends a complete description: the caller's offer creates the call, the callee's answer
   accepts it. The descriptions are stored on the call row only while it can still be answered or is
   live, are erased when it ends, are returned only to the other participant, and never appear in a
   log, a push or a realtime frame. Realtime frames and push wake-ups carry `callId` and an event name
   only; the phone then reads the call through the authorized route. Trickle ICE is a later
   optimisation, not a correctness need.
4. **State is the server's, and every transition has a cause.** `Ringing` → `Active` (answered) or
   `Declined` (callee), `Cancelled` (caller), `Missed` (unanswered for 45 s). `Active` → `Ended` (either
   hangs up) or `Lost` (neither phone has confirmed the call for 60 s — both send a heartbeat every
   20 s while connected). Lazy on every read and swept by the five-minute pass, so a dead phone never
   leaves a call "in progress". The first answer wins; a second is a conflict.
5. **Network path.** ICE servers come from configuration: STUN URLs (`CIRAVA_ICE_STUN_URLS`), and TURN
   URLs with a shared secret (`CIRAVA_TURN_URLS`, `CIRAVA_TURN_SECRET`) from which the server mints a
   one-hour credential per person (the coturn REST convention). **The default is none**: host
   candidates only. A public STUN service (for example Google's) is not used by default because it
   tells a third party every caller's address; the owner may opt in. Peer to peer also means each phone
   learns the other's network address — inherent to direct media, and why a relay-only mode exists
   as a later option once TURN does.
6. **The screen says what the connection is.** "Calling…"/"Ringing" until answered; "Connecting…"
   until the peer connection itself reports connected; "Connected" only then, with the elapsed time
   from that moment; "Couldn't connect" when ICE fails, with the reason that it may need a relay
   server on this network. Mute, speaker and camera reflect the local tracks' real state. No screen
   is shown for a call the server does not hold.
7. **Arriving calls.** In the foreground, the realtime frame opens the incoming screen. In the
   background, the push wake-up raises a high-priority call notification (full-screen where the
   platform grants it). Integration with the system telephony stack (`core-telecom`) is deferred: it
   changes how calls look on the lock screen, not whether they connect.
8. **History.** `GET /v1/calls` lists the person's own calls — the other party, audio or video, times,
   final state and who ended it — for 30 days, then upkeep deletes them. No description survives a
   call's end.
9. **Library.** `io.github.webrtc-sdk:android` from Maven Central (the community build of Google's
   WebRTC that Google no longer publishes itself), pinned to a release more than two weeks old.

## Alternatives considered

- **Signalling over the WebSocket's client frames** — rejected for now: REST gets authorization,
  idempotency, rate limits and tests from the existing machinery, and a non-trickle exchange needs
  only two descriptions.
- **A hosted calling SDK** — rejected: a provider, a cost and a third party in the media path, for a
  one-to-one call two phones can carry themselves.
- **Group calls by mesh** — rejected: n² streams from phones on mobile data.

## Consequences

- Owner decisions: a TURN service (coturn on the production host, or a hosted one) before calls can
  be promised between networks; whether to opt into a public STUN.
- Two-device verification needs a second endpoint; `infra/local/call-peer.html` is a browser peer
  that signs in through the local mail sink and speaks the same four calls.

## Findings from device verification (2026-10-30)

- **An empty first gather.** WebRTC on Android learns the phone's networks asynchronously after its
  factory starts. A peer connection made in that first moment finished gathering in ~10 ms with no
  candidate at all, and the first build sent that description anyway — a call that could never
  connect. Now a description with no candidate is never sent: the connection alone is rebuilt
  (microphone and camera kept) and gathering tried again, up to three times 700 ms apart, and only
  then is "couldn't connect" reported. On the phone the second attempt found 4 candidates.
- **One helper library, two copies.** The WebRTC build and Google's Navigation SDK both bundle
  Chromium's `org.jni_zero`. The copies were compared class by class (same API throughout; the
  Navigation SDK's is a superset), and the build drops WebRTC's copy (`app/build.gradle.kts`,
  `strippedWebrtcAar`); the AAR is otherwise unchanged.
- **Browsers hide host addresses.** A desktop browser offers mDNS (`*.local`) host candidates,
  which the phone cannot resolve; the call still connects because the browser checks the phone's
  real candidate and the phone answers it (peer-reflexive). Two phones on one network exchange
  real addresses and need neither.
