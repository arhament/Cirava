package com.cirava.app.domain.permission

import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.InvitationId
import com.cirava.app.domain.circle.Membership
import com.cirava.app.domain.identity.AccountId
import java.time.Instant

/**
 * Everything a subject can be asked to do in Phase 4. Only actions with a real
 * consumer exist here; a `ViewLocation`-style action is deliberately absent until the
 * grant model that must govern it exists (docs/adr/0007).
 */
enum class Action {
    ViewCircle,
    ViewMembers,
    UpdateCircle,
    DissolveCircle,
    LeaveCircle,
    InviteMember,
    RevokeInvitation,
    ConfirmMember,
    RemoveMember,
    ChangeMemberRole,
    TransferOwnership
}

sealed interface Resource {
    val circleId: CircleId

    data class CircleResource(override val circleId: CircleId) : Resource

    data class MemberResource(
        override val circleId: CircleId,
        val accountId: AccountId
    ) : Resource

    data class InvitationResource(
        override val circleId: CircleId,
        val invitationId: InvitationId,
        val inviter: AccountId
    ) : Resource
}

/**
 * The facts a decision is made from. Assembled by a service from the repository and
 * the clock; the evaluator itself reads nothing else, which is what keeps it pure.
 */
data class AuthorizationContext(
    val circle: Circle,
    val subjectMembership: Membership?,
    val targetMembership: Membership? = null,
    val now: Instant
)

/** On what grounds an action was allowed. Shown to users; "why can I do this?" */
enum class Basis {
    ActiveMembership,
    OwnerRole,
    AdminRole,
    Inviter
}

/** Why an action was refused. Shown to users; "why can't I do this?" */
enum class DenialReason {
    NotAMember,
    MembershipNotActive,
    CircleNotActive,
    InsufficientRole,
    CannotActOnSelf,
    CannotActOnOwner,
    OwnerMustTransferFirst,
    TargetNotFound,
    TargetNotActiveMember,
    ResourceMismatch
}

sealed interface Decision {
    data class Allowed(val basis: Basis) : Decision
    data class Denied(val reason: DenialReason) : Decision

    val isAllowed: Boolean get() = this is Allowed
}
