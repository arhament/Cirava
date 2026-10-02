package com.cirava.app.domain.permission

import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.InvitationId
import com.cirava.app.domain.circle.Membership
import com.cirava.app.domain.driving.DrivingShareGrant
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.messaging.Conversation
import com.cirava.app.domain.messaging.ConversationId
import com.cirava.app.domain.messaging.ConversationMembership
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
    ViewDriving,

    /**
     * Consent-gated per **trip**: allowed by a `TripShareGrant` from the target to the
     * circle for that trip, and by nothing else. A location grant does not imply it — a
     * trip discloses a destination, which is more than a position (docs/adr/0043).
     */
    ViewTrip,

    // Planner (docs/adr/0044). Circle-owned, and membership is deliberately not edit access:
    // seeing and creating belong to the circle, changing a gathering belongs to its host.
    ViewPlanner,
    ViewGathering,
    CreateGathering,
    EditGathering,
    CancelGathering,
    /** The invitee's own answer. Nobody RSVPs on anyone else's behalf. */
    RespondToGathering,
    ManageAttendees,
    /**
     * Consent-gated per **gathering**: whether this viewer may see an attendee on their way
     * to it. Attending is not agreeing to be followed there, so neither a location grant
     * nor a trip grant unlocks this one (docs/adr/0044).
     */
    ViewGatheringArrival,
    ManageTask,
    CompleteTask,
    ManageShoppingList,
    ViewAnnouncement,
    CreateAnnouncement,

    // Automation (docs/adr/0046). Creating a rule belongs to the circle, like creating a gathering:
    // membership is what a rule needs, and a rule grants nothing by existing. Editing and deleting
    // belong to its **owner** — a rule is a sentence somebody wrote about their own life, and an
    // owner or admin rewriting it would be writing in somebody else's voice.
    //
    // There is deliberately no `ExecuteAutomation`. It would be the wrong question: at execution the
    // engine asks for the permission the **action** needs, so a rule that reveals a location is
    // checked for ViewLocation and one that messages for SendMessage. An ExecuteAutomation action
    // would be a second, weaker gate that looked like authorization and was not.
    CreateAutomation,
    EditOwnAutomation,
    DeleteOwnAutomation,
    ViewAutomation,
    ViewAutomationExecution,

    // Messaging (docs/adr/0028). Decided on the subject's *conversation* membership before the circle
    // gate; a circle conversation additionally needs the circle and the circle membership alive. No role is read.
    ViewConversation,
    SendMessage,
    LeaveConversation,
    EditOwnMessage,
    DeleteOwnMessage,
    ReactToMessage,

    /** On a `MemberResource`: both people active members of the active circle — the only relationship that opens a direct conversation. */
    StartDirectConversation
}

sealed interface Resource {
    /**
     * The circle a resource belongs to. Null only for a direct conversation, which has
     * none (docs/adr/0028); every other resource names its circle, and the circle gate
     * denies a null as a mismatch, so no existing rule is widened by this.
     */
    val circleId: CircleId?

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

    /**
     * One trip: the circle it was shared with, the person travelling, and **which** trip.
     *
     * The trip id is part of the resource rather than left to the caller's lookup on
     * purpose. A per-trip grant that the rule cannot check against a trip id is only as
     * good as every caller that fetches one, and a caller that fetched the traveller's
     * *other* grant would silently open a journey nobody shared (docs/adr/0043).
     */
    data class TripResource(
        override val circleId: CircleId,
        val traveller: AccountId,
        val tripId: com.cirava.app.domain.navigation.TripId
    ) : Resource

    /**
     * One gathering: the circle it belongs to, which gathering, and who is hosting it.
     *
     * The host travels with the resource because "may I edit this?" is answered by who
     * owns it, and a rule that had to trust the caller to have looked the host up would be
     * only as strong as every caller (the lesson of `TripResource`, docs/adr/0043).
     */
    data class GatheringResource(
        override val circleId: CircleId,
        val gatheringId: com.cirava.app.domain.planner.GatheringId,
        val host: AccountId
    ) : Resource

    /** One attendee's progress to one gathering — the resource `ViewGatheringArrival` decides on. */
    data class GatheringAttendeeResource(
        override val circleId: CircleId,
        val gatheringId: com.cirava.app.domain.planner.GatheringId,
        val attendee: AccountId
    ) : Resource

    /** One task; [creator] is carried for the same reason a gathering carries its host. */
    data class TaskResource(
        override val circleId: CircleId,
        val taskId: com.cirava.app.domain.planner.TaskId,
        val creator: AccountId
    ) : Resource

    /**
     * One automation rule (docs/adr/0046). Carries its **owner**, for the same reason
     * [MessageResource] carries its sender: ownership has to be the rule's answer, not the caller's.
     * Phase 16 found `EditOwnMessage` allowed on the conversation alone with the service checking
     * afterwards — safe with one caller on one device, unsafe the moment a server accepts the action
     * from anywhere. This does not repeat it.
     *
     * [circleId] is null for a personal rule, which has no circle to be gated on.
     */
    data class AutomationResource(
        override val circleId: CircleId?,
        val automationId: com.cirava.app.domain.automation.AutomationId,
        val owner: AccountId
    ) : Resource

    /** A conversation; [circleId] is set exactly for a circle conversation. */
    data class ConversationResource(
        val conversationId: ConversationId,
        override val circleId: CircleId?
    ) : Resource

    /**
     * One message: the conversation it is in, that conversation's circle (null for a direct
     * one), which message, and **who sent it**.
     *
     * The sender travels with the resource for the third time in this codebase, for the reason
     * [TripResource] and [GatheringResource] already give: "may I change this?" is answered by
     * who owns it, and a rule that cannot see the owner is only as strong as every caller.
     *
     * Until Phase 16 this one *was* every caller: the evaluator allowed `EditOwnMessage` on the
     * conversation alone and `MessagingService` checked `senderId != me` afterwards. That is safe
     * with one caller on one device and unsafe the moment a server accepts the same action from
     * anywhere. Now the rule refuses it (docs/adr/0045).
     */
    data class MessageResource(
        val conversationId: ConversationId,
        override val circleId: CircleId?,
        val messageId: com.cirava.app.domain.messaging.MessageId,
        val sender: AccountId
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
    /** Null only for a direct conversation, which has no circle; the circle gate denies every circle action on a null. */
    val circle: Circle?,
    val subjectMembership: Membership?,
    val targetMembership: Membership? = null,
    val now: Instant,
    val locationGrant: LocationShareGrant? = null,
    /** The target's driving grant for this circle, if the service found one. Consulted only by [Action.ViewDriving]. */
    val drivingGrant: DrivingShareGrant? = null,
    /** The target's grant for the trip being asked about, if the service found one. Consulted only by [Action.ViewTrip]. */
    val tripGrant: com.cirava.app.domain.navigation.TripShareGrant? = null,
    /** The gathering being acted on, for its host, visibility and whether it is still on. Planner actions only. */
    val gathering: com.cirava.app.domain.planner.Gathering? = null,
    /** The **subject's own** invitation to that gathering, if they have one. Absence means not invited. */
    val attendee: com.cirava.app.domain.planner.Attendee? = null,
    /** The attendee's grant for the gathering being asked about. Consulted only by [Action.ViewGatheringArrival]. */
    val gatheringGrant: com.cirava.app.domain.planner.GatheringShareGrant? = null,
    /** The conversation and the subject's membership of it, if the service found them. Consulted only by conversation actions. */
    val conversation: Conversation? = null,
    val conversationMembership: ConversationMembership? = null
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
    DrivingGrant,

    /** The target explicitly shared this trip with this circle. The only basis on which a trip is visible. */
    TripGrant,

    /** It is the subject's own gathering to run. */
    GatheringHost,

    /** The subject was invited to this gathering. */
    GatheringAttendee,

    /** The attendee chose to let this circle see them on their way to this gathering. */
    GatheringGrant,

    /** An active member of the conversation itself (and, for a circle conversation, of its living circle). */
    ConversationMember,

    /** The subject wrote the thing being changed. An automation rule is its author's (docs/adr/0046). */
    Ownership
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
    DrivingGrantRevoked,

    // Trips (docs/adr/0043). A trip is shared per trip, so these are separate from the location reasons.
    NoTripGrant,
    TripGrantExpired,
    TripGrantRevoked,

    // Planner (docs/adr/0044).
    /** Only the person hosting a gathering may change it. */
    NotTheHost,

    /** This gathering was only shared with the people invited to it. */
    NotInvited,

    /** It was called off; there is nothing left to answer or change. */
    GatheringCancelled,

    /** The attendee has not shared this gathering with this circle — their choice, and a complete answer. */
    NoGatheringGrant,
    GatheringGrantExpired,
    GatheringGrantRevoked,

    // Messaging (docs/adr/0028)
    NotAConversationMember,
    ConversationMembershipEnded,
    ConversationClosed,

    /** Only the person who sent a message edits, deletes or withdraws it. */
    NotTheSender,

    /**
     * Only the person who wrote an automation rule changes or removes it — not an admin, not the
     * circle's owner (docs/adr/0046).
     */
    NotTheOwner
}

sealed interface Decision {
    data class Allowed(val basis: Basis) : Decision
    data class Denied(val reason: DenialReason) : Decision

    val isAllowed: Boolean get() = this is Allowed
}
