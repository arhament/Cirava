package com.cirava.app.domain.permission

import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.InvitationId
import com.cirava.app.domain.circle.Membership
import com.cirava.app.domain.driving.DrivingShareGrant
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.share.LocationShareGrant
import java.time.Instant

/**
 * Everything a subject can be asked to do. Only actions with a real consumer exist
 * here.
 *
 * [ViewLocation] is the one consent-gated action: it is allowed by a
 * [LocationShareGrant] from the target and by nothing else (docs/adr/0012). No role
 * reaches it. It arrived only once the grant model existed, which is why Phase 4
 * deliberately left it out.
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
    TransferOwnership,
    ViewLocation,

    // Safety (docs/adr/0019). The subject alone starts, ends and resolves their own workflow;
    // the audience circle's active members may view it and acknowledge an alert. No role is read.
    StartSafetySession,
    CompleteSafetySession,
    CancelSafetySession,
    ViewSafety,
    AcknowledgeSafetyAlert,
    ResolveSafetyAlert,

    /** Consent-gated like [ViewLocation]: allowed by a `DrivingShareGrant` from the target to the circle, and by nothing else (docs/adr/0025). */
    ViewDriving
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

    /** A safety session or alert: the circle it is visible to and the person it is about. */
    data class SafetyResource(
        override val circleId: CircleId,
        val subject: AccountId
    ) : Resource
}

/**
 * The facts a decision is made from. Assembled by a service from the repository and
 * the clock; the evaluator itself reads nothing else, which is what keeps it pure.
 *
 * [locationGrant] is the grant from the target to the subject, if the service found
 * one. It is consulted only by [Action.ViewLocation]; supplying it never widens any
 * other decision.
 */
data class AuthorizationContext(
    val circle: Circle,
    val subjectMembership: Membership?,
    val targetMembership: Membership? = null,
    val now: Instant,
    val locationGrant: LocationShareGrant? = null,
    /** The target's driving grant for this circle, if the service found one. Consulted only by [Action.ViewDriving]. */
    val drivingGrant: DrivingShareGrant? = null
)

/** On what grounds an action was allowed. Shown to users; "why can I do this?" */
enum class Basis {
    ActiveMembership,
    OwnerRole,
    AdminRole,
    Inviter,

    /** The target explicitly granted this. The only basis on which location is ever visible. */
    LocationGrant,

    /** It is the subject's own safety workflow. */
    SafetySubject,

    /** An active member of the circle the subject chose as audience. */
    SafetyAudience,

    /** The target chose to let this circle see that they are driving. */
    DrivingGrant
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
    ResourceMismatch,
    NoLocationGrant,
    LocationGrantExpired,
    LocationGrantRevoked,

    /** Only the person who gave consent may withdraw it. */
    NotTheGranter,

    /** Only the person a safety workflow is about may start, end or resolve it. */
    NotTheSubject,

    NoDrivingGrant,
    DrivingGrantExpired,
    DrivingGrantRevoked
}

sealed interface Decision {
    data class Allowed(val basis: Basis) : Decision
    data class Denied(val reason: DenialReason) : Decision

    val isAllowed: Boolean get() = this is Allowed
}
