# ADR 0007 — The permission boundary

**Status:** Accepted
**Date:** 2026-09-15

## Context

The competitor model this product exists to replace is "one account controls
everyone": a parent role that implies unlimited visibility. That model is a single
`if (role == OWNER) allowEverything()` and it fails the moment consent, scope, expiry
or revocation need to exist. Cirava's promise — *who can see me, what, why, for how
long, and can I revoke it* — requires every capability question to be answered by one
explicit, explainable, deterministic function.

## Decisions

1. **One evaluator.** `PermissionEvaluator.evaluate(subject, action, resource, context)
   : Decision`. Pure: no I/O, no UI, no clock reads (`now` is in the context). Same
   inputs, same answer.
2. **Every decision carries its reason.** `Allowed(basis)` or `Denied(reason)`. The
   circle detail screen renders these verbatim. "Why can't I?" is never answered with
   a code.
3. **Gates before rules.** The subject must hold an `Active` membership in an active
   circle, and the resource must belong to that circle, before any action rule runs. A
   removed, left, expired, suspended, pending or invited member is denied *everything*,
   including viewing. An expired or dissolved circle denies everything, including to
   its owner.
4. **Role is an input, never a bypass.** Ownership unlocks exactly: rename, invite,
   confirm, dissolve, remove admins and members, change roles, transfer. Nothing in the
   table grants an owner or admin access to any member's data. There is no
   `allowEverything` branch, and the test suite asserts the specific denials that would
   reveal one.
5. **Consent-gated actions are structurally different and do not exist yet.** A future
   `ViewLocation` will require an explicit *grant* from the resource owner — scoped,
   time-bounded, revocable — as part of the context, and no role will substitute for
   it. That action is deliberately absent from `Action` until the grant model exists;
   `PermissionEvaluatorTest` asserts no location action is present. Adding one without
   its grant rule would be precisely the role-as-bypass mistake.
6. **The client's decision is a view.** The rule table is written to be portable: the
   backend must enforce the same policy independently on every request. Nothing above
   the evaluator may assume its answer is final.
7. **Explicit action set.** Eleven actions, each with a consumer in this phase. Future
   actions (location, history, safety, messaging, gatherings, shared resources) are
   documented in SECURITY.md as planned, not represented as fake capabilities.

## Consequences

- Twenty-six evaluator tests pin the table, denial-first: self-promotion, admin
  performing owner-only operations, removed-member access, sole-owner leaving,
  removing the owner, expired temporary circle, cross-circle resources.
- UI buttons are enabled only from an `Allowed` decision, and disabled ones show the
  reason. The UI never infers authorization from navigation or from a role label.
- Adding a new capability means adding an `Action`, a rule, and its denial tests — not
  a role check in a screen.
