package com.cirava.app.domain.circle

import com.cirava.app.domain.identity.AccountId
import java.time.Instant

/**
 * One input to authorization, never the answer. `Owner` and `Admin` unlock circle
 * *management*; neither implies access to any member's sensitive data, which will be
 * governed by explicit grants (docs/adr/0007).
 */
enum class Role {
    Owner,
    Admin,
    Member
}

enum class MembershipState {
    /** A targeted invitation exists for this account. Not yet a member. */
    Invited,

    /** Accepted via a link; awaiting confirmation by someone who can invite. */
    Pending,

    Active,

    /** Temporarily without access. Reversible. */
    Suspended,

    /** Removed by someone with authority. Terminal. */
    Removed,

    /** Chose to leave. Terminal. */
    Left,

    /** The circle or invitation window ended. Terminal. */
    Expired;

    val isTerminal: Boolean
        get() = this == Removed || this == Left || this == Expired
}

/**
 * Membership answers "is this account in the circle, and in what standing". It does
 * not answer "what may they do" — see `domain/permission`.
 */
data class Membership(
    val circleId: CircleId,
    val accountId: AccountId,
    val role: Role,
    val state: MembershipState,
    val since: Instant,
    val updatedAt: Instant
)

/**
 * The membership state machine. Every edge not listed is invalid, and the exhaustive
 * table in MembershipTransitionsTest is the contract.
 *
 * Declining an invitation is not a transition: a declined targeted invitation removes
 * the `Invited` record, because nothing was ever joined.
 */
object MembershipTransitions {

    private val allowed: Map<MembershipState, Set<MembershipState>> = mapOf(
        MembershipState.Invited to setOf(MembershipState.Pending, MembershipState.Expired),
        MembershipState.Pending to setOf(MembershipState.Active, MembershipState.Expired),
        MembershipState.Active to setOf(
            MembershipState.Suspended,
            MembershipState.Left,
            MembershipState.Removed,
            MembershipState.Expired
        ),
        MembershipState.Suspended to setOf(
            MembershipState.Active,
            MembershipState.Removed,
            MembershipState.Expired
        ),
        MembershipState.Removed to emptySet(),
        MembershipState.Left to emptySet(),
        MembershipState.Expired to emptySet()
    )

    fun canTransition(from: MembershipState, to: MembershipState): Boolean =
        to in allowed.getValue(from)
}
