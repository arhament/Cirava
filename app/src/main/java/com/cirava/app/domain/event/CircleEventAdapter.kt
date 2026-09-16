package com.cirava.app.domain.event

import com.cirava.app.domain.circle.CircleEvent
import com.cirava.app.domain.circle.CircleRepository
import com.cirava.app.domain.circle.Membership
import com.cirava.app.domain.circle.MembershipState
import com.cirava.app.domain.circle.Role
import com.cirava.app.domain.identity.AccountId
import java.util.UUID
import javax.inject.Inject

/**
 * Turns a circle audit event into the event(s) it means for one person, or none.
 *
 * The rules are the addressing rules: the actor never hears about their own action; a
 * person hears about a circle only while they are an active member of it, except for
 * the two facts that are *about* their membership ending (removal, expiry); managers
 * hear who joined and left; the affected person hears about their own role, ownership
 * or sharing. Everything is derived from the repository's memberships *after* the
 * change, which the services have already authorized (docs/adr/0016).
 */
class CircleEventAdapter @Inject constructor(
    private val repository: CircleRepository
) {

    suspend fun forRecipient(event: CircleEvent, recipient: AccountId): CiravaEvent? {
        if (event.actor == recipient) return null
        val memberships = repository.getMemberships(event.circleId)
        val mine = memberships.firstOrNull { it.accountId == recipient }
        val active = mine?.state == MembershipState.Active
        val manager = active && (mine!!.role == Role.Owner || mine.role == Role.Admin)

        val (kind, priority, category) = when (event) {
            is CircleEvent.InvitationCreated ->
                if (event.recipient == recipient) Triple(EventKind.InvitationReceived, EventPriority.Normal, EventCategory.Circle) else return null
            is CircleEvent.InvitationAccepted ->
                if (manager) Triple(EventKind.MemberJoined, EventPriority.Normal, EventCategory.Circle) else return null
            is CircleEvent.MemberConfirmed ->
                if (event.member == recipient) Triple(EventKind.MembershipConfirmed, EventPriority.Normal, EventCategory.Circle) else return null
            is CircleEvent.MemberLeft ->
                if (manager) Triple(EventKind.MemberLeft, EventPriority.Informational, EventCategory.Circle) else return null
            is CircleEvent.MemberRoleChanged ->
                if (event.member == recipient && active) Triple(EventKind.RoleChanged(event.from, event.to), EventPriority.Normal, EventCategory.Circle) else return null
            is CircleEvent.OwnershipTransferred ->
                if (event.to == recipient && active) Triple(EventKind.OwnershipReceived, EventPriority.Important, EventCategory.Circle) else return null
            is CircleEvent.MemberRemoved ->
                if (event.member == recipient) Triple(EventKind.RemovedFromCircle, EventPriority.Important, EventCategory.Circle) else return null
            is CircleEvent.CircleDissolved ->
                if (wasMember(mine)) Triple(EventKind.CircleDissolved, EventPriority.Normal, EventCategory.Circle) else return null
            is CircleEvent.CircleExpired ->
                if (wasMember(mine)) Triple(EventKind.CircleExpired, EventPriority.Normal, EventCategory.Circle) else return null
            is CircleEvent.LocationShareGranted ->
                if (event.recipient == recipient && active) Triple(EventKind.LocationShareGranted, EventPriority.Important, EventCategory.Location) else return null
            is CircleEvent.LocationShareRevoked ->
                if (event.recipient == recipient && active) Triple(EventKind.LocationShareRevoked, EventPriority.Important, EventCategory.Location) else return null
            // Nothing to tell anyone: the actor did it, the other members' view is unchanged, or
            // (MembershipExpired) the circle-level event that always accompanies it carries the news.
            is CircleEvent.CircleCreated, is CircleEvent.CircleUpdated, is CircleEvent.MembershipExpired,
            is CircleEvent.InvitationDeclined, is CircleEvent.InvitationRevoked -> return null
        }
        return CiravaEvent(
            id = EventId(UUID.randomUUID().toString()),
            occurredAt = event.at,
            category = category,
            priority = priority,
            recipient = recipient,
            actor = event.actor,
            circleId = event.circleId,
            kind = kind
        )
    }

    /** Dissolution/expiry moves memberships to Expired first, so "was a member" is Active, Suspended or just-Expired — never an invitee. */
    private fun wasMember(mine: Membership?): Boolean =
        mine != null && mine.state in setOf(MembershipState.Active, MembershipState.Suspended, MembershipState.Expired)
}
