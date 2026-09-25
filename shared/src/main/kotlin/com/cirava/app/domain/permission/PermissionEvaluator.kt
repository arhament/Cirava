package com.cirava.app.domain.permission

import com.cirava.app.domain.circle.CircleLifecyclePolicy
import com.cirava.app.domain.circle.MembershipState
import com.cirava.app.domain.circle.Role
import com.cirava.app.domain.driving.DrivingGrantPolicy
import com.cirava.app.domain.driving.DrivingGrantState
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.share.GrantPolicy
import com.cirava.app.domain.location.share.GrantState

/**
 * The single place that answers: *may this subject perform this action on this
 * resource, under this relationship, right now?*
 *
 * Properties that everything above relies on:
 * - **Pure and deterministic.** Same inputs, same decision. No I/O, no UI, no clock
 *   reads — `now` arrives in the context.
 * - **Explainable.** Every decision names its basis or reason.
 * - **Role is not a bypass.** There is no `if (owner) allow`. Ownership unlocks
 *   specific management actions in the table below and nothing else.
 * - **Portable.** The rule table is written so the backend can enforce the same
 *   policy independently; the client's decision is a view, never the authority.
 *
 * Gate rules run before any action rule: a circle that is not active, or a subject
 * who is not an active member, is denied everything — a removed member does not get
 * to *view* the circle they were removed from.
 *
 * [Action.ViewLocation] is consent-gated: after the gate, the *only* thing consulted
 * is a grant from the target to the subject. The subject's role is never read on that
 * path, so an owner without a grant is denied exactly like a member without one.
 *
 * Safety actions are subject-gated: the person a session or alert is about may start
 * it (while an active member — a check-in needs an audience) and may complete, cancel,
 * resolve and view it *whatever happens to that membership afterwards*; any other active
 * member of the audience circle may view it and acknowledge an alert. An owner has no
 * more say over someone else's safety workflow than a member.
 */
object PermissionEvaluator {

    fun evaluate(
        subject: AccountId,
        action: Action,
        resource: Resource,
        context: AuthorizationContext
    ): Decision {
        // Own-record safety actions are decided before the gate: the subject of a session or
        // alert is a fact fixed at creation, and losing the audience circle afterwards must not
        // trap them in it (ADR 0019 amendment). Nobody else gets anything here.
        ownSafetyRecord(subject, action, resource)?.let { return it }

        // Conversation actions are decided on the conversation's own membership, before the circle
        // gate: a direct conversation has no circle to gate on, and a circle conversation is
        // additionally held to its circle and the circle membership (ADR 0028).
        conversationRule(subject, action, resource, context)?.let { return it }

        gate(subject, resource, context)?.let { return it }

        // Past the gate the circle and the membership are the ones the gate checked.
        val membership = context.subjectMembership!!
        return when (action) {
            Action.ViewCircle,
            Action.ViewMembers -> Decision.Allowed(Basis.ActiveMembership)

            Action.LeaveCircle ->
                if (membership.role == Role.Owner) Decision.Denied(DenialReason.OwnerMustTransferFirst)
                else Decision.Allowed(Basis.ActiveMembership)

            Action.UpdateCircle,
            Action.InviteMember,
            Action.ConfirmMember -> managerOnly(membership.role)

            Action.DissolveCircle -> ownerOnly(membership.role)

            Action.RevokeInvitation -> when {
                resource !is Resource.InvitationResource -> Decision.Denied(DenialReason.ResourceMismatch)
                resource.inviter == subject -> Decision.Allowed(Basis.Inviter)
                else -> managerOnly(membership.role)
            }

            Action.RemoveMember -> onMember(subject, resource, context) { target ->
                when {
                    target.role == Role.Owner -> Decision.Denied(DenialReason.CannotActOnOwner)
                    target.state.isTerminal -> Decision.Denied(DenialReason.TargetNotActiveMember)
                    membership.role == Role.Owner -> Decision.Allowed(Basis.OwnerRole)
                    membership.role == Role.Admin && target.role == Role.Member ->
                        Decision.Allowed(Basis.AdminRole)
                    else -> Decision.Denied(DenialReason.InsufficientRole)
                }
            }

            Action.ChangeMemberRole,
            Action.TransferOwnership -> onMember(subject, resource, context) { target ->
                when {
                    membership.role != Role.Owner -> Decision.Denied(DenialReason.InsufficientRole)
                    action == Action.ChangeMemberRole && target.role == Role.Owner ->
                        Decision.Denied(DenialReason.CannotActOnOwner)
                    target.state != MembershipState.Active ->
                        Decision.Denied(DenialReason.TargetNotActiveMember)
                    else -> Decision.Allowed(Basis.OwnerRole)
                }
            }

            // Starting needs a live audience, so it keeps the full gate. The other subject-only
            // actions were answered in ownSafetyRecord; reaching here means the actor is not the subject.
            Action.StartSafetySession -> onSafety(resource) { safety ->
                if (safety.subject == subject) Decision.Allowed(Basis.SafetySubject)
                else Decision.Denied(DenialReason.NotTheSubject)
            }

            Action.CompleteSafetySession,
            Action.CancelSafetySession,
            Action.ResolveSafetyAlert -> onSafety(resource) { Decision.Denied(DenialReason.NotTheSubject) }

            Action.ViewSafety -> onSafety(resource) { Decision.Allowed(Basis.SafetyAudience) }

            Action.AcknowledgeSafetyAlert -> onSafety(resource) { safety ->
                if (safety.subject == subject) Decision.Denied(DenialReason.CannotActOnSelf)
                else Decision.Allowed(Basis.SafetyAudience)
            }

            // Consent-gated exactly like ViewLocation: the target's grant for this circle, effective now,
            // or nothing. The subject's role is never read; an owner without a grant is a member without one.
            Action.ViewTrip -> onTrip(subject, resource, context) { trip, target ->
                val grant = context.tripGrant
                when {
                    target.state != MembershipState.Active -> Decision.Denied(DenialReason.TargetNotActiveMember)
                    // The grant must be this traveller's, for this circle, and for *this* trip.
                    // A grant for one of their other trips is no grant for this one.
                    grant == null || grant.granter != target.accountId || grant.circleId != context.circle!!.id ||
                        grant.tripId != trip.tripId -> Decision.Denied(DenialReason.NoTripGrant)
                    else -> when (com.cirava.app.domain.navigation.TripGrantPolicy.evaluate(grant, context.now)) {
                        com.cirava.app.domain.navigation.TripGrantState.Revoked -> Decision.Denied(DenialReason.TripGrantRevoked)
                        com.cirava.app.domain.navigation.TripGrantState.Expired -> Decision.Denied(DenialReason.TripGrantExpired)
                        com.cirava.app.domain.navigation.TripGrantState.Granted -> Decision.Allowed(Basis.TripGrant)
                    }
                }
            }

            Action.ViewDriving -> onMember(subject, resource, context) { target ->
                val grant = context.drivingGrant
                when {
                    target.state != MembershipState.Active -> Decision.Denied(DenialReason.TargetNotActiveMember)
                    grant == null || grant.granter != target.accountId || grant.circleId != context.circle!!.id ->
                        Decision.Denied(DenialReason.NoDrivingGrant)
                    else -> when (DrivingGrantPolicy.evaluate(grant, context.now)) {
                        DrivingGrantState.Revoked -> Decision.Denied(DenialReason.DrivingGrantRevoked)
                        DrivingGrantState.Expired -> Decision.Denied(DenialReason.DrivingGrantExpired)
                        DrivingGrantState.Granted -> Decision.Allowed(Basis.DrivingGrant)
                    }
                }
            }

            // Reaching here with a conversation action means the resource was not a conversation.
            Action.ViewConversation, Action.SendMessage, Action.LeaveConversation,
            Action.EditOwnMessage, Action.DeleteOwnMessage, Action.ReactToMessage -> Decision.Denied(DenialReason.ResourceMismatch)

            // The one relationship that opens a direct conversation: two active members of one active circle.
            // The gate held the subject to that; the target is held to it here. Role is never read.
            Action.StartDirectConversation -> onMember(subject, resource, context) { target ->
                if (target.state != MembershipState.Active) Decision.Denied(DenialReason.TargetNotActiveMember)
                else Decision.Allowed(Basis.ActiveMembership)
            }

            Action.ViewLocation -> onMember(subject, resource, context) { target ->
                val grant = context.locationGrant
                when {
                    target.state != MembershipState.Active ->
                        Decision.Denied(DenialReason.TargetNotActiveMember)
                    // A grant for a different pair or circle is no grant at all.
                    grant == null ||
                        grant.granter != target.accountId ||
                        grant.recipient != subject ||
                        grant.circleId != context.circle!!.id -> Decision.Denied(DenialReason.NoLocationGrant)
                    else -> when (GrantPolicy.evaluate(grant, context.now)) {
                        GrantState.Revoked -> Decision.Denied(DenialReason.LocationGrantRevoked)
                        GrantState.Expired -> Decision.Denied(DenialReason.LocationGrantExpired)
                        GrantState.Granted -> Decision.Allowed(Basis.LocationGrant)
                    }
                }
            }
        }
    }

    /**
     * Conversation actions (ADR 0028). Facts read, in order: the resource is the conversation
     * the context describes; the subject's own conversation membership exists and is active;
     * the conversation is open; for a circle conversation, the circle is the conversation's,
     * alive, and the subject is an active member of it. Nothing about role, ever. Whether a
     * particular message is the subject's own, or inside their interval, is the service's
     * own-record check on top of this.
     */
    private fun conversationRule(subject: AccountId, action: Action, resource: Resource, context: AuthorizationContext): Decision? {
        val conversationAction = action == Action.ViewConversation || action == Action.SendMessage || action == Action.LeaveConversation ||
            action == Action.EditOwnMessage || action == Action.DeleteOwnMessage || action == Action.ReactToMessage
        // A circle action on a conversation resource, or a conversation action elsewhere, is a mismatch, never a circle answer.
        if (resource is Resource.ConversationResource && !conversationAction) return Decision.Denied(DenialReason.ResourceMismatch)
        if (!conversationAction || resource !is Resource.ConversationResource) return null
        val conversation = context.conversation ?: return Decision.Denied(DenialReason.ResourceMismatch)
        if (conversation.id != resource.conversationId || conversation.circleId != resource.circleId) return Decision.Denied(DenialReason.ResourceMismatch)
        val membership = context.conversationMembership ?: return Decision.Denied(DenialReason.NotAConversationMember)
        if (membership.conversationId != conversation.id || membership.accountId != subject) return Decision.Denied(DenialReason.ResourceMismatch)
        if (membership.state.isTerminal) return Decision.Denied(DenialReason.ConversationMembershipEnded)
        // Leaving a closed conversation is still the person's right; everything else needs it open.
        if (!conversation.isActive && action != Action.LeaveConversation) return Decision.Denied(DenialReason.ConversationClosed)
        if (conversation.circleId != null) {
            val circle = context.circle ?: return Decision.Denied(DenialReason.ResourceMismatch)
            if (circle.id != conversation.circleId) return Decision.Denied(DenialReason.ResourceMismatch)
            if (!CircleLifecyclePolicy.isActive(circle, context.now)) return Decision.Denied(DenialReason.CircleNotActive)
            val circleMembership = context.subjectMembership ?: return Decision.Denied(DenialReason.NotAMember)
            if (circleMembership.accountId != subject || circleMembership.circleId != conversation.circleId) return Decision.Denied(DenialReason.ResourceMismatch)
            if (circleMembership.state != MembershipState.Active) return Decision.Denied(DenialReason.MembershipNotActive)
        }
        return Decision.Allowed(Basis.ConversationMember)
    }

    private fun gate(subject: AccountId, resource: Resource, context: AuthorizationContext): Decision? {
        val circle = context.circle ?: return Decision.Denied(DenialReason.ResourceMismatch)
        if (resource.circleId != circle.id) return Decision.Denied(DenialReason.ResourceMismatch)
        if (!CircleLifecyclePolicy.isActive(circle, context.now)) {
            return Decision.Denied(DenialReason.CircleNotActive)
        }
        val membership = context.subjectMembership
            ?: return Decision.Denied(DenialReason.NotAMember)
        if (membership.accountId != subject || membership.circleId != circle.id) {
            return Decision.Denied(DenialReason.ResourceMismatch)
        }
        if (membership.state != MembershipState.Active) {
            return Decision.Denied(DenialReason.MembershipNotActive)
        }
        return null
    }

    private fun managerOnly(role: Role): Decision = when (role) {
        Role.Owner -> Decision.Allowed(Basis.OwnerRole)
        Role.Admin -> Decision.Allowed(Basis.AdminRole)
        Role.Member -> Decision.Denied(DenialReason.InsufficientRole)
    }

    private fun ownerOnly(role: Role): Decision =
        if (role == Role.Owner) Decision.Allowed(Basis.OwnerRole)
        else Decision.Denied(DenialReason.InsufficientRole)

    /**
     * Safety rules read exactly two facts after the gate: that the resource is a safety
     * resource, and whether the subject *is* the person it is about. The gate has already
     * required an active membership of the audience circle, which is what makes the
     * subject an audience member; no role is consulted on any safety path (docs/adr/0019).
     */
    /**
     * The subject's own session or alert: complete, cancel, resolve, view. Decided on one
     * fact — the actor *is* the subject — with no circle, membership or role consulted, so a
     * person who left or was removed, or whose circle ended, can still close what is theirs.
     * Any other actor, and any other action, falls through to the gate and the table.
     */
    private fun ownSafetyRecord(subject: AccountId, action: Action, resource: Resource): Decision? {
        val own = action == Action.CompleteSafetySession || action == Action.CancelSafetySession ||
            action == Action.ResolveSafetyAlert || action == Action.ViewSafety
        if (!own || resource !is Resource.SafetyResource || resource.subject != subject) return null
        return Decision.Allowed(Basis.SafetySubject)
    }

    private inline fun onSafety(resource: Resource, rule: (Resource.SafetyResource) -> Decision): Decision {
        if (resource !is Resource.SafetyResource) return Decision.Denied(DenialReason.ResourceMismatch)
        return rule(resource)
    }

    /**
     * A trip resource and the traveller's membership, checked to be the same person in the
     * same circle before any consent question is asked. Shaped like [onMember] so a trip
     * gets no weaker a relationship check than a member does.
     */
    private inline fun onTrip(
        subject: AccountId,
        resource: Resource,
        context: AuthorizationContext,
        rule: (trip: Resource.TripResource, target: com.cirava.app.domain.circle.Membership) -> Decision
    ): Decision {
        if (resource !is Resource.TripResource) return Decision.Denied(DenialReason.ResourceMismatch)
        if (resource.traveller == subject) return Decision.Denied(DenialReason.CannotActOnSelf)
        val target = context.targetMembership
            ?: return Decision.Denied(DenialReason.TargetNotFound)
        if (target.accountId != resource.traveller || target.circleId != resource.circleId) {
            return Decision.Denied(DenialReason.ResourceMismatch)
        }
        return rule(resource, target)
    }

    private inline fun onMember(
        subject: AccountId,
        resource: Resource,
        context: AuthorizationContext,
        rule: (target: com.cirava.app.domain.circle.Membership) -> Decision
    ): Decision {
        if (resource !is Resource.MemberResource) return Decision.Denied(DenialReason.ResourceMismatch)
        if (resource.accountId == subject) return Decision.Denied(DenialReason.CannotActOnSelf)
        val target = context.targetMembership
            ?: return Decision.Denied(DenialReason.TargetNotFound)
        if (target.accountId != resource.accountId || target.circleId != resource.circleId) {
            return Decision.Denied(DenialReason.ResourceMismatch)
        }
        return rule(target)
    }
}
