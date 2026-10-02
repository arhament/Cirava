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

        // Editing and deleting one's own automation is decided before the gate, for the same reason
        // the two above are: a **personal** rule has no circle at all, so a gate that begins by
        // loading one would make a rule about somebody's own phone unanswerable. Ownership is a fact
        // fixed when the rule was written and does not depend on a circle outliving it.
        //
        // The consequence is deliberate: somebody removed from a circle can still delete the rule
        // they wrote in it. That is good hygiene rather than a hole — whether the rule *runs* is
        // decided at execution by the action's own permission, which denies once they are no longer a
        // member. Edit-time authorization protects the author; execution-time authorization protects
        // everybody else (docs/adr/0046 decision 10).
        ownAutomation(subject, action, resource)?.let { return it }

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

            // ---- planner (docs/adr/0044) -------------------------------------------------------------
            // Membership opens the circle's plans; it does not open editing. A gathering belongs to
            // whoever is hosting it, and a task to the circle that has to get it done.

            Action.ViewPlanner,
            Action.ViewAnnouncement,
            Action.CreateAnnouncement,
            Action.CreateGathering,
            Action.ManageShoppingList -> Decision.Allowed(Basis.ActiveMembership)

            /**
             * A gathering is visible to the circle, unless it was deliberately limited to the
             * people invited — which is what makes a surprise possible at all.
             */
            Action.ViewGathering -> onGathering(resource, context) { gathering, plan ->
                when {
                    plan.visibility == com.cirava.app.domain.planner.GatheringVisibility.Circle ->
                        Decision.Allowed(Basis.ActiveMembership)
                    gathering.host == subject -> Decision.Allowed(Basis.GatheringHost)
                    context.attendee?.accountId == subject -> Decision.Allowed(Basis.GatheringAttendee)
                    else -> Decision.Denied(DenialReason.NotInvited)
                }
            }

            // Changing a gathering is the host's alone. An owner is not a co-host: they may end
            // something inappropriate (below), not quietly rewrite someone else's plans.
            Action.EditGathering,
            Action.ManageAttendees -> onGathering(resource, context) { gathering, plan ->
                when {
                    plan.isCancelled -> Decision.Denied(DenialReason.GatheringCancelled)
                    gathering.host == subject -> Decision.Allowed(Basis.GatheringHost)
                    else -> Decision.Denied(DenialReason.NotTheHost)
                }
            }

            /**
             * Cancelling is the host's, and additionally the circle's management — a circle must be
             * able to call off something posted in its name without being able to edit it.
             */
            Action.CancelGathering -> onGathering(resource, context) { gathering, plan ->
                when {
                    plan.isCancelled -> Decision.Denied(DenialReason.GatheringCancelled)
                    gathering.host == subject -> Decision.Allowed(Basis.GatheringHost)
                    membership.role == Role.Owner -> Decision.Allowed(Basis.OwnerRole)
                    membership.role == Role.Admin -> Decision.Allowed(Basis.AdminRole)
                    else -> Decision.Denied(DenialReason.NotTheHost)
                }
            }

            /** Only the invitee answers, and only while there is something to answer. */
            Action.RespondToGathering -> onGathering(resource, context) { _, plan ->
                val invitation = context.attendee
                when {
                    plan.isCancelled -> Decision.Denied(DenialReason.GatheringCancelled)
                    invitation == null || invitation.accountId != subject ->
                        Decision.Denied(DenialReason.NotInvited)
                    invitation.gatheringId != plan.id -> Decision.Denied(DenialReason.ResourceMismatch)
                    else -> Decision.Allowed(Basis.GatheringAttendee)
                }
            }

            /**
             * Consent-gated exactly like a trip: the attendee's grant for *this* gathering, effective
             * now, or nothing. Being at the same gathering is not consent to be watched approaching it.
             */
            Action.ViewGatheringArrival -> onGatheringAttendee(subject, resource, context) { target, ref ->
                val grant = context.gatheringGrant
                when {
                    target.state != MembershipState.Active -> Decision.Denied(DenialReason.TargetNotActiveMember)
                    grant == null || grant.granter != target.accountId || grant.circleId != context.circle!!.id ||
                        grant.gatheringId != ref.gatheringId -> Decision.Denied(DenialReason.NoGatheringGrant)
                    else -> when (com.cirava.app.domain.planner.GatheringGrantPolicy.evaluate(grant, context.now)) {
                        com.cirava.app.domain.planner.GatheringGrantState.Revoked ->
                            Decision.Denied(DenialReason.GatheringGrantRevoked)
                        com.cirava.app.domain.planner.GatheringGrantState.Expired ->
                            Decision.Denied(DenialReason.GatheringGrantExpired)
                        com.cirava.app.domain.planner.GatheringGrantState.Granted ->
                            Decision.Allowed(Basis.GatheringGrant)
                    }
                }
            }

            /**
             * Anyone in the circle may tick off a circle's task — that is what a shared list is for,
             * and a family should not need permission to take the bins out. Editing or deleting it is
             * the creator's, or the circle's management.
             */
            Action.CompleteTask -> onTask(resource) { Decision.Allowed(Basis.ActiveMembership) }

            // ---- automation (docs/adr/0046) -----------------------------------------------------
            // Creating belongs to the circle, exactly like CreateGathering: membership is what a rule
            // needs, and a rule grants nothing by existing. Viewing likewise — a circle's rules are
            // part of how that circle behaves, and a member who cannot see them cannot understand why
            // their phone buzzed.
            Action.CreateAutomation,
            Action.ViewAutomation,
            Action.ViewAutomationExecution -> Decision.Allowed(Basis.ActiveMembership)

            // Answered by `ownAutomation` before the gate. Reaching here means the resource was not
            // an automation at all, which that function already reported — so this branch exists for
            // exhaustiveness and must never run.
            Action.EditOwnAutomation,
            Action.DeleteOwnAutomation -> Decision.Denied(DenialReason.ResourceMismatch)

            /**
             * Editing and deleting belong to the rule's **owner** and to nobody else — not an admin,
             * not the circle's owner. A rule is a sentence somebody wrote about their own life, and
             * rewriting it would be writing in their voice; an owner who disagrees with a rule can
             * remove the member or the circle, which are their decisions to make.
             *
             * Decided from the resource's own `owner`, so the rule answers the question rather than
             * trusting a caller who already knows what it wants to hear.
             */
            Action.ManageTask -> onTask(resource) { task ->
                when {
                    task.creator == subject -> Decision.Allowed(Basis.ActiveMembership)
                    membership.role == Role.Owner -> Decision.Allowed(Basis.OwnerRole)
                    membership.role == Role.Admin -> Decision.Allowed(Basis.AdminRole)
                    else -> Decision.Denied(DenialReason.InsufficientRole)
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
        // Two shapes, deliberately not one. Whole-conversation actions are decided on the
        // conversation; anything done *to a message* names the message and its sender, so the rule
        // can check ownership itself instead of trusting whoever called it (docs/adr/0045).
        val conversationAction = action == Action.ViewConversation || action == Action.SendMessage || action == Action.LeaveConversation
        val messageAction = action == Action.EditOwnMessage || action == Action.DeleteOwnMessage || action == Action.ReactToMessage
        // A circle action on a messaging resource, or a messaging action elsewhere, is a mismatch, never a circle answer.
        if (resource is Resource.ConversationResource && !conversationAction) return Decision.Denied(DenialReason.ResourceMismatch)
        if (resource is Resource.MessageResource && !messageAction) return Decision.Denied(DenialReason.ResourceMismatch)
        if (conversationAction && resource !is Resource.ConversationResource) return null
        if (messageAction && resource !is Resource.MessageResource) return null
        if (!conversationAction && !messageAction) return null

        val conversationId = when (resource) {
            is Resource.ConversationResource -> resource.conversationId
            is Resource.MessageResource -> resource.conversationId
            else -> return null
        }
        val conversation = context.conversation ?: return Decision.Denied(DenialReason.ResourceMismatch)
        if (conversation.id != conversationId || conversation.circleId != resource.circleId) return Decision.Denied(DenialReason.ResourceMismatch)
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
        // Editing and deleting are the sender's alone. Reacting deliberately is not: reacting to
        // somebody else's message is the whole point of a reaction, so membership is enough.
        if (resource is Resource.MessageResource &&
            (action == Action.EditOwnMessage || action == Action.DeleteOwnMessage) &&
            resource.sender != subject
        ) {
            return Decision.Denied(DenialReason.NotTheSender)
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
     * A gathering resource and the gathering the context carries, checked to be the same
     * one. The resource names the gathering so the rule can verify it rather than trusting
     * whichever row a caller happened to load (docs/adr/0044).
     */
    private inline fun onGathering(
        resource: Resource,
        context: AuthorizationContext,
        rule: (Resource.GatheringResource, com.cirava.app.domain.planner.Gathering) -> Decision
    ): Decision {
        if (resource !is Resource.GatheringResource) return Decision.Denied(DenialReason.ResourceMismatch)
        val gathering = context.gathering ?: return Decision.Denied(DenialReason.TargetNotFound)
        if (gathering.id != resource.gatheringId || gathering.circleId != resource.circleId ||
            gathering.host != resource.host
        ) {
            return Decision.Denied(DenialReason.ResourceMismatch)
        }
        return rule(resource, gathering)
    }

    /**
     * One attendee's progress to one gathering: the attendee's membership is checked to be
     * the same person in the same circle before consent is consulted, exactly as [onTrip]
     * does for a traveller.
     */
    private inline fun onGatheringAttendee(
        subject: AccountId,
        resource: Resource,
        context: AuthorizationContext,
        rule: (target: com.cirava.app.domain.circle.Membership, Resource.GatheringAttendeeResource) -> Decision
    ): Decision {
        if (resource !is Resource.GatheringAttendeeResource) return Decision.Denied(DenialReason.ResourceMismatch)
        if (resource.attendee == subject) return Decision.Denied(DenialReason.CannotActOnSelf)
        val target = context.targetMembership ?: return Decision.Denied(DenialReason.TargetNotFound)
        if (target.accountId != resource.attendee || target.circleId != resource.circleId) {
            return Decision.Denied(DenialReason.ResourceMismatch)
        }
        return rule(target, resource)
    }

    /**
     * Changing or removing a rule, decided from the resource's own `owner` (docs/adr/0046).
     *
     * Reads the owner off the resource rather than taking a caller's word for it, for the reason
     * Phase 16 established with `MessageResource`: `EditOwnMessage` was allowed on the conversation
     * alone with the service checking the sender afterwards, which is safe with one caller on one
     * device and unsafe the moment a server accepts the action from anywhere.
     *
     * Null when this is not an automation ownership question, so the caller falls through to the gate.
     */
    private fun ownAutomation(subject: AccountId, action: Action, resource: Resource): Decision? {
        if (action != Action.EditOwnAutomation && action != Action.DeleteOwnAutomation) return null
        if (resource !is Resource.AutomationResource) return Decision.Denied(DenialReason.ResourceMismatch)
        return if (resource.owner == subject) Decision.Allowed(Basis.Ownership)
        else Decision.Denied(DenialReason.NotTheOwner)
    }

    private inline fun onTask(resource: Resource, rule: (Resource.TaskResource) -> Decision): Decision {
        if (resource !is Resource.TaskResource) return Decision.Denied(DenialReason.ResourceMismatch)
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
