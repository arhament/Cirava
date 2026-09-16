package com.cirava.app.domain.circle

import com.cirava.app.domain.identity.AccountId
import java.time.Instant

/**
 * The audit contract for sensitive circle changes: who did what, to whom, when.
 *
 * Events carry identifiers and roles only — never tokens, never names, never location.
 * Locally they are appended to the repository so "who changed this and when" is
 * answerable in tests and on the detail screen; the durable audit log is a backend
 * responsibility (SECURITY.md).
 *
 * [actor] is null only for system-driven changes such as expiry.
 */
sealed interface CircleEvent {
    val circleId: CircleId
    val actor: AccountId?
    val at: Instant

    data class CircleCreated(
        override val circleId: CircleId,
        override val actor: AccountId,
        override val at: Instant,
        val kind: CircleKind
    ) : CircleEvent

    data class CircleUpdated(
        override val circleId: CircleId,
        override val actor: AccountId,
        override val at: Instant
    ) : CircleEvent

    data class CircleDissolved(
        override val circleId: CircleId,
        override val actor: AccountId,
        override val at: Instant
    ) : CircleEvent

    data class CircleExpired(
        override val circleId: CircleId,
        override val at: Instant
    ) : CircleEvent {
        override val actor: AccountId? get() = null
    }

    data class InvitationCreated(
        override val circleId: CircleId,
        override val actor: AccountId,
        override val at: Instant,
        val invitationId: InvitationId,
        val recipient: AccountId?
    ) : CircleEvent

    data class InvitationAccepted(
        override val circleId: CircleId,
        override val actor: AccountId,
        override val at: Instant,
        val invitationId: InvitationId,
        val resultingState: MembershipState
    ) : CircleEvent

    data class InvitationDeclined(
        override val circleId: CircleId,
        override val actor: AccountId,
        override val at: Instant,
        val invitationId: InvitationId
    ) : CircleEvent

    data class InvitationRevoked(
        override val circleId: CircleId,
        override val actor: AccountId,
        override val at: Instant,
        val invitationId: InvitationId
    ) : CircleEvent

    data class MemberConfirmed(
        override val circleId: CircleId,
        override val actor: AccountId,
        override val at: Instant,
        val member: AccountId
    ) : CircleEvent

    data class MemberRoleChanged(
        override val circleId: CircleId,
        override val actor: AccountId,
        override val at: Instant,
        val member: AccountId,
        val from: Role,
        val to: Role
    ) : CircleEvent

    data class OwnershipTransferred(
        override val circleId: CircleId,
        override val actor: AccountId,
        override val at: Instant,
        val to: AccountId
    ) : CircleEvent

    data class MemberRemoved(
        override val circleId: CircleId,
        override val actor: AccountId,
        override val at: Instant,
        val member: AccountId
    ) : CircleEvent

    data class MemberLeft(
        override val circleId: CircleId,
        override val actor: AccountId,
        override val at: Instant
    ) : CircleEvent

    data class MembershipExpired(
        override val circleId: CircleId,
        override val at: Instant,
        val member: AccountId
    ) : CircleEvent {
        override val actor: AccountId? get() = null
    }

    /** [actor] is the granter. Consent is the granter's act and is recorded as such. */
    data class LocationShareGranted(
        override val circleId: CircleId,
        override val actor: AccountId,
        override val at: Instant,
        val recipient: AccountId,
        val expiresAt: Instant?
    ) : CircleEvent

    data class LocationShareRevoked(
        override val circleId: CircleId,
        override val actor: AccountId,
        override val at: Instant,
        val recipient: AccountId
    ) : CircleEvent
}
