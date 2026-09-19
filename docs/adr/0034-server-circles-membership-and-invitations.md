# ADR 0034 — Circles, membership and invitations live on the server

**Status:** Accepted (implemented in Phase 11d)
**Date:** 2026-09-19

## Context

Phase 4 built circles as a local, reactive store on one phone with the rules proven
by 218 domain tests; ADR 0031 made those rules a shared evaluator and a golden table;
11b and 11c gave the server a foundation and real accounts. What was still missing was
the thing a circle is for: two people, two phones, one relationship. `joinedAt` was a
phone's guess, an invitation could be created but never delivered, and nothing could
tell a phone that someone else had changed the circle.

## Decision

1. **The server is the authority on every circle fact.** `circles`, `memberships`,
   `invitations` and `circle_events` are PostgreSQL tables (V003). Ids are server
   UUIDs, `since` is the server's clock the moment a membership becomes what it is
   (the joinedAt Phase 10 could only approximate), lifecycle is computed at read time
   by the shared `CircleLifecyclePolicy` and recorded by a maintenance pass. A partial
   unique index guarantees one live owner per circle; ownership transfer demotes the
   old owner and promotes the new one in a single commit.

2. **One evaluator, fed from rows.** `CircleAuthority` builds the shared
   `AuthorizationContext` from the circle and membership rows inside the mutation's
   own transaction and asks the same `PermissionEvaluator` the app runs. There is no
   second rule set. `CircleAuthorityParityTest` writes every circle-family case of
   `AuthorizationGolden` into the real tables and asserts the server's decision equals
   the recorded one — the second half of ADR 0031's promise, now kept; the cases it
   skips are the evaluator's input-hygiene cases (a membership of another person
   handed in as the subject's), which a store lookup cannot reproduce.

3. **Every mutation is one transaction, serialised per circle, idempotent per attempt.**
   The circle row is locked `FOR UPDATE`; the rules from the Phase 4 services run
   unchanged (state machines from `shared/`); the `circle_events` line and the outbox
   event are written in the same commit. A rule's refusal inside the transaction
   rolls the whole thing back. Every POST carries the actor's `Idempotency-Key`, so a
   retry after a lost answer replays. Outbox events: `CircleCreated`, `CircleUpdated`,
   `CircleDissolved`, `CircleExpired`, `InvitationCreated`, `InvitationAccepted`,
   `InvitationDeclined`, `InvitationRevoked`, `MemberJoined`, `MemberLeft`,
   `MemberRemoved`, `RoleChanged`, `OwnershipTransferred` — ids only.

4. **Invitations are bearer links, redeemed once, decided by the server.** The token
   (256 random bits) is returned exactly once at creation and stored only as its
   SHA-256; a link redemption locks the invitation row, so a single-use link is won by
   exactly one of two people accepting at the same instant (tested). A link joiner is
   `Pending` until someone who can invite confirms; a targeted recipient is `Invited`
   the moment the invitation exists and `Active` the moment they accept. Declining or
   revoking a targeted invitation erases the invited record. The app hands the link
   (`cirava://join/<token>`) to the system share sheet — the person chooses the
   channel they trust — and receives it through an intent filter; an `https` app link
   waits for the hosted domain in 11e.

5. **What a person sees is what they may see.** The snapshot (`GET /v1/circles`) and
   every mutation answer with a `CircleView` decided by the evaluator: a non-active
   member (invited, pending) sees the circle and only their own standing; an active
   member sees every membership and the history; invitations are listed to their
   inviter and to owners and admins, never with tokens.

6. **The phone keeps an encrypted cache and says how fresh it is.**
   `CachedCircleRepository` implements the same `CircleRepository` every feature
   reads, persisted under the Keystore (codec v1) so a restart shows what the server
   last said rather than nothing. `CircleSync` pulls the snapshot when a session
   appears and whenever the app comes to the foreground, replaces the account's
   circles with the server's list (left, removed, dissolved and expired circles drop
   out), and turns unseen server history into local `CircleEvent`s exactly once — so
   the Phase 7 notification pipeline fires for changes made on other phones. Sign-out
   wipes it. `CircleSyncState` (never synced / syncing / synced at / offline since /
   local only) is shown on the circle list; offline, nothing is presented as current
   and every command answers `CircleError.Unavailable` without touching the cache.

7. **Commands are a boundary, screens are unchanged.** `CircleCommands` has two
   implementations: `LocalCircleCommands` (the Phase 4 services, used when no backend
   address is configured and by the existing device tests) and `BackendCircleCommands`
   (the server, under a fresh idempotency key per attempt, the answer applied to the
   cache before the screen hears "done"). A server refusal comes back as the exact
   `CircleError` the server named through a prefixed `reason`, so the copy the Phase 4
   screens already have stays right.

## Alternatives considered

- **Deriving local events from cache diffs** — rejected: a diff guesses; the server's
  `circle_events` are facts with ids, announced once.
- **Returning tokens in listings so any device can re-share** — rejected: the token is
  the whole secret; it is handed out once and kept only on the device that asked.
- **Optimistic local mutation with later reconciliation** — rejected for circles: a
  membership shown as active that the server refuses is a lie about who can see
  whom. The app waits for the answer and says when it cannot get one.

## Consequences

- Phase 12 attaches location sharing to server memberships through the same
  `authenticated { }` + `CircleAuthority` path; Phase 15 does the same for circle
  conversations.
- 11e's push replaces the foreground pull with a wake-up that calls the same
  `CircleSync.refresh`.
- The existing Phase 4–10 device tests run unchanged over `LocalCircleCommands` and
  the persisted cache; `CircleBackendDeviceTest` drives two full client stacks on the
  Xiaomi through the LAN backend.
