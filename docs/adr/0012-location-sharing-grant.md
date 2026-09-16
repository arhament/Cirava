# ADR 0012 — The location-sharing grant

**Status:** Accepted (domain, evaluator and live answers implemented locally; UI
controls and enforcement authority REQUIRE BACKEND)
**Date:** 2026-09-16

## Context

Phase 4 established that membership is not permission and left `ViewLocation` out of
the action set because the consent object that must govern it did not exist. ADR 0003
commits Cirava to consent-symmetric visibility and an undisableable view audit log.
Phase 5 defines the consent object and the authorisation contract, without pretending
the delivery or the audit exist.

## Decision

1. **`LocationShareGrant`** — `id`, `granter`, `recipient`, `circleId`, `scope`,
   `createdAt`, `expiresAt?`, `state` (`Granted` / `Expired` / `Revoked`), `revokedAt?`.
   A person cannot grant to themselves; expiry must follow creation; `Revoked` and
   `revokedAt` travel together. Expiry is computed at the moment of use, never scheduled.
2. **One scope: `Continuous`.** `CurrentOnly`, `TripOnly` and `EmergencyOnly` are named
   here and arrive with the features that consume them.
3. **`Action.ViewLocation`** is allowed when, and only when: the Phase 4 gate passes
   (active circle, subject an active member), the target is an active member, and a
   grant exists whose granter is the target, recipient is the subject, circle matches,
   state is `Granted` and expiry has not passed. The evaluator never reads the subject's
   role on this path. An owner or admin without a grant is denied exactly like a member.
4. **Only the granter revokes.** Recipient, admin and owner receive `NotTheGranter`.
   Consent is the granter's act and is recorded as `LocationShareGranted` /
   `LocationShareRevoked` events naming the two accounts and the time — never a position.
5. **`LocationSharingService`** answers `grant`, `revoke`, `authorizeView`,
   `whoCanSeeMe` and `whoCanISee`. The two live answers re-evaluate as grants,
   memberships and circles change: removal, leaving, expiry, revocation and dissolution
   end visibility on the next emission without touching the grant.
6. **No share/stop control in the production UI yet.** The location screen and circle
   detail *read* grants ("Who may see this", "What is shared") and, with one local
   account, honestly say no one. A control that creates a grant would promise
   reciprocity and an audit trail that only the backend can provide (ADR 0003). Tests
   create grants through the real service.

## Consequences

- The client evaluator is a UX and defence-in-depth view. The backend, when it exists,
  enforces the same rule table independently, is the authority for grants, and records
  every view.
- "Who may see me" is answerable today from local state, which is the boundary the
  reciprocal-consent UX of a later phase will build on.
