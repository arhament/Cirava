# ADR 0006 — Circle domain and membership lifecycle

**Status:** Accepted
**Date:** 2026-09-15

## Context

Every later capability — location, places, safety, driving, gatherings, messaging, AI —
will ask "may this person do this, to this resource, under this relationship?" The
relationship is the circle. If it is modelled as a group with a member list, that
question has no honest answer; if it is modelled as a boundary with explicit
memberships, roles and states, it does.

## Decisions

1. **A circle is a relationship boundary, not a chat.** `Circle` carries only identity,
   kind, creator, creation time and lifecycle. Everything about people is on
   `Membership`; everything about capability is in `domain/permission`.
2. **Kind carries expiry.** `CircleKind.Temporary(expiresAt)` — a temporary circle
   cannot exist without an end, and a permanent one cannot acquire one by accident.
   There is no nullable `expiresAt` on the circle.
3. **Expiry is computed, not scheduled.** `CircleLifecyclePolicy.evaluate(circle, now)`
   is pure and is consulted on every permission check. A missed timer cannot keep an
   expired circle alive. `CircleService.reconcileExpiry` only *records* what the policy
   already decided, so the events exist.
4. **Membership is not authorization.** `Membership(role, state)` answers "in what
   standing"; `PermissionEvaluator` answers "what may they do". A `Boolean isMember`
   would collapse "active owner" and "removed member" into the same truth.
5. **Seven membership states with an explicit transition table**, tested exhaustively
   (all 49 pairs): `Invited → Pending → Active ↔ Suspended`; `Active → Left | Removed`;
   any non-terminal → `Expired`; `Removed`, `Left`, `Expired` have no exits. Declining an
   invitation is not a transition: it deletes the `Invited` record because nothing was
   joined.
6. **Link joins are `Pending` until confirmed; targeted joins go straight to `Active`.**
   The inviter has already chosen a targeted recipient; anyone could have followed a
   link.
7. **Three roles, one owner.** `Owner`, `Admin`, `Member`; exactly one `Owner` per
   circle, enforced by `transferOwnership` flipping both memberships in one operation
   and `changeRole` refusing `Owner` as a target role.
8. **Every sensitive change appends a `CircleEvent`** naming actor, target and time,
   with identifiers only — never tokens, names or location. This is the audit contract;
   durable storage is a backend responsibility.
9. **Local storage is in-memory and says so.** `LocalCircleRepository` is process-
   lifetime, not persistence. Room was not added: nothing can reach this data outside
   tests until sign-in exists, and adding a database for data nobody can see would be
   speculative.

## Consequences

- Circle IDs are provisional UUIDs until a backend assigns them.
- Multi-account collaboration, invitation delivery, cross-device state and durable
  audit all **require a backend**; the client contracts are fixed now so that work is
  additive.
- Because the UI's `main` graph is unreachable without sign-in (Phase 3b), the circle
  screens are verified on hardware through instrumented tests that drive the real
  ViewModel, services and repository with only identity substituted.
