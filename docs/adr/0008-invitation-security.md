# ADR 0008 — Invitation security

**Status:** Accepted
**Date:** 2026-09-15

## Context

An invitation is the way a stranger becomes a member. If it can be guessed, replayed,
stolen, or made to grant more than membership, it is the front door to every later
capability. It is also the channel most likely to be abused socially — repeated,
unwanted, coercive.

## Decisions

1. **The token is a bearer secret and is typed as one.** `InvitationToken` wraps
   `Secret`: 32 bytes from `SecureRandom`, base64url, never a sequential id, never
   printable (`InvitationToken(***)`), readable only through an explicit `expose()` at
   the single place that hands it to a delivery channel.
2. **Bounded by time and by use.** `expiresAt` is mandatory (default 7 days, maximum
   30); `maxUses` defaults to 1. Acceptance checks expiry against the clock and marks
   the invitation `Expired` when it finds it so.
3. **Bound to a recipient when targeted.** A targeted invitation accepted by anyone
   else is rejected with `WrongRecipient` and nothing is created. A link invitation
   creates a `Pending` membership that must be confirmed.
4. **Revocable until accepted**, by the inviter or by an owner/admin. Revoking a
   targeted invitation deletes the `Invited` record.
5. **Acceptance grants exactly one thing:** a `Member`-role membership in that circle.
   Never a role, never a permission on any other circle, never any data access.
   `CircleServicesTest` asserts a newly joined member cannot invite or dissolve.
6. **The inviter cannot accept their own invitation.** Prevents an owner minting
   memberships for accounts they control to pad a circle.
7. **State machine with an explicit table:** `Created → Pending → Accepted | Declined |
   Expired | Revoked`; `Created → Revoked`. `Sent` is a delivery state and is added
   only when delivery exists.
8. **Events carry the invitation id, never the token.** The audit trail cannot leak the
   secret it describes.

## What requires a backend

Delivery (nothing can carry a token to another person yet), server-side validity
checks on redemption, invitation caps and rate limits per circle and per inviter,
recipient-side blocking of unwanted inviters. The invite screen states plainly that
invitations cannot be sent yet and never shows the token, because there is nothing to
do with it.

## Consequences

- Replay, theft, expiry, revocation and self-acceptance each have a failing-path test
  over the real repository.
- Because the token is a `Secret`, printing an `Invitation` or a `CircleEvent` cannot
  disclose it; the service test asserts this.
