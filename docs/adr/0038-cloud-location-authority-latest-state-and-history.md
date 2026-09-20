# ADR 0038 — Cloud location authority: consent, latest state, history, audit

**Status:** Accepted (implemented in Phase 12). Extends ADR 0012 (grants) to the server; the temporary scopes it named arrive as bounded validity.
**Date:** 2026-09-20

## Context

Until Phase 12 a location existed only on the phone that produced it and the consent
model (`LocationShareGrant`, ADR 0012) existed only in memory. Making a location visible
on another phone means a server that holds the point, decides who may see it, and
never lets "the GPS produced a point" or "a packet arrived" stand in for "this person
authorised this viewer, now" or "this position is current".

## Decision

1. **Consent is a row the evaluator reads.** `location_grants` (V005) is the server copy
   of `LocationShareGrant`: one live grant per (circle, granter, recipient), created only
   by the granter, revoked only by the granter, expiring on the server's clock. On every
   `ViewLocation` decision `CircleAuthority.context` loads the pair's *latest* grant —
   whatever its state, so a denial says *why* (revoked, expired, none) — and the same
   `PermissionEvaluator` the app runs decides. The parity test runs the seven golden
   consent cases from rows. Membership is never consent; roles never bypass it.
2. **Four concerns, four objects.** `latest_locations` (one row per account, upserted —
   what a viewer is shown), `location_history` (a bounded trail, separate so the hot
   upsert never grows a table and retention/deletion/export have their own dataset),
   `location_publications` (the per-device sequence cursor), `location_audit` (actor,
   subject, circle, action, time — **never a coordinate**). Coordinates are
   `geography(Point, 4326)`; no spatial index exists yet because every Phase 12 read is
   by a set of account ids, and an index is created with the first query that needs it
   and its measured plan.
3. **Two clocks, never merged.** `captured_at` is the device's account of the fix;
   `received_at` is the server's. A publish is refused (per point, with a reason) when
   the capture is more than 60 s ahead of the server, older than 24 h, out of range, or
   carries an impossible accuracy/speed/bearing (`LocationPublicationRules`, shared, so
   the phone never sends what the server refuses). Nothing is rewritten to "now".
4. **The monotonic rule.** A point replaces the latest row only if its capture is newer
   than the row's; a late packet cannot move a person backwards, and two devices cannot
   flap — the latest valid capture from any authorised device wins. A `deviceSeq` at or
   below the device's cursor is a retry: acknowledged, applied nowhere twice.
5. **Freshness is the reader's.** Live / Recent / Aging / Stale are classified from
   `capturedAt` against the reader's clock with the shared `FreshnessPolicy`; the
   server's classification travels only as a hint. "Live" means within `liveWithin`
   (30 s, provisional as ever). A request that succeeds proves nothing about age.
6. **The snapshot is the authority on visibility.** `GET /v1/circles/{id}/locations`
   evaluates every active member for the caller and answers `visible` (with points) and
   `unavailable` (`NotShared` or `NeverPublished` — the one reason a fellow member is
   entitled to). No route answers by account id. It carries a version (`ETag`) so a
   poll is a 304 when nothing changed.
7. **History is bounded hard and has no UI yet.** Points are kept only when spaced by
   `minSpacing` (5 min) and capped per account (400); retention deletes past 1 day; all
   three are configuration. The free tier's 0.5 GiB decided the defaults. A person can
   delete their trail and their point now (`DELETE /v1/location/history`); the trail's
   UI, export and longer retention are Phase 21's, with this contract already in place.
8. **Publishing state is the person's and honest.** `LocationPublicationState` —
   NotSharing / Preparing / Sharing(mode) / Paused(reason) / Unavailable(reason) /
   Revoked — is what the location screen shows. Publishing never starts because the app
   launched: it needs the session, the person's switch, at least one live grant they
   gave, and a provider. It ends with any of them; sign-out and session revocation
   withdraw the device's point on the server in the same commit as the revocation.
9. **Mocked and approximate stay marked.** The row keeps `mocked` and `precision`; the
   phone caps precision at what the OS granted whatever the switch says; the viewer's
   presentation carries both as caveats.

## Alternatives considered

- **Coordinates in the audit or the outbox** — rejected: identifiers only; a coordinate
  in an ordinary log is a leak by design.
- **Client timestamps for ordering** — rejected: the server's `received_at` orders,
  `captured_at` measures age, neither trusts the other.
- **One table for latest and trail** — rejected: the write patterns and the privacy
  policies differ; scale separates them (§69 of the plan).
- **A spatial index up front** — rejected until a query needs it (§67).

## Consequences

- SECURITY.md gains the location cloud's controls; TESTING.md the suites.
- Phase 13 (map production) reads `RemoteLocation` through `MemberLocationSource`;
  Phase 21 reads `location_history`; Phase 18 (automation) reads the same `geography`.
