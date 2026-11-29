package com.cirava.backend.circles

import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleError
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.CircleKind
import com.cirava.app.domain.circle.CircleLifecycle
import com.cirava.app.domain.circle.CircleLifecyclePolicy
import com.cirava.app.domain.circle.CircleOutcome
import com.cirava.app.domain.circle.InvitationId
import com.cirava.app.domain.circle.InvitationRejection
import com.cirava.app.domain.circle.InvitationState
import com.cirava.app.domain.circle.InvitationTransitions
import com.cirava.app.domain.circle.Membership
import com.cirava.app.domain.circle.MembershipState
import com.cirava.app.domain.circle.MembershipTransitions
import com.cirava.app.domain.circle.Role
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.permission.Action
import com.cirava.app.domain.permission.Resource
import com.cirava.backend.events.OutboxWriter
import com.cirava.backend.infrastructure.Tokens
import com.cirava.backend.persistence.Db
import com.cirava.backend.persistence.Tx
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Circle authority (docs/adr/0034): the rules the app's Phase 4 services proved,
 * executed on the server inside one transaction per mutation. The circle row is
 * locked for the mutation, so two devices changing one circle at once are serialised
 * and the second sees the first's result; every change writes its `circle_events`
 * line and its outbox event in the same commit. Every id and instant here is the
 * server's.
 */
class CircleService(private val db: Db, private val outbox: OutboxWriter, private val clock: Clock) {
    private val log = org.slf4j.LoggerFactory.getLogger(CircleService::class.java)

    /** What a caller may see of one circle, decided by the evaluator over the same rows. */
    data class View(
        val circle: Circle,
        val memberships: List<Membership>,
        val invitations: List<InvitationRow>,
        val events: List<CircleEventRow>
    )

    data class CreatedInvitation(val invitation: InvitationRow, val token: String, val view: View)

    // ---- reads ------------------------------------------------------------------------------------------------

    suspend fun snapshot(actor: UUID): List<View> = db.read { tx ->
        val now = clock.instant()
        CircleStore.circlesFor(tx, actor).map { circle -> view(tx, UUID.fromString(circle.id.value), actor, now) }
    }

    suspend fun viewOf(actor: UUID, circleId: UUID): View? = db.read { tx ->
        val now = clock.instant()
        val mine = CircleStore.getMembership(tx, circleId, actor)
        if (mine == null || mine.state.isTerminal) null else view(tx, circleId, actor, now)
    }

    /**
     * The circle as this person may see it. A non-active member (invited, pending,
     * suspended) sees the circle and their own standing; an active member sees every
     * membership and the history; an inviter sees their own invitations and an
     * owner or admin sees them all. Tokens are never part of a view.
     */
    private fun view(tx: Tx, circleId: UUID, actor: UUID, now: Instant): View {
        val stored = CircleStore.getCircle(tx, circleId) ?: throw IllegalStateException("circle vanished")
        val circle = stored.copy(lifecycle = CircleLifecyclePolicy.evaluate(stored, now))
        val resource = Resource.CircleResource(circle.id)
        val members = CircleStore.memberships(tx, circleId)
        val seesMembers = CircleAuthority.allows(tx, actor, Action.ViewMembers, resource, now)
        val seesAll = CircleAuthority.allows(tx, actor, Action.InviteMember, resource, now)
        val invitations = if (seesMembers) CircleStore.invitations(tx, circleId).filter { seesAll || it.inviter == actor } else emptyList()
        val events = if (CircleAuthority.allows(tx, actor, Action.ViewCircle, resource, now)) CircleStore.events(tx, circleId) else emptyList()
        return View(
            circle = circle,
            memberships = if (seesMembers) members else members.filter { it.accountId.value == actor.toString() },
            invitations = invitations,
            events = events
        )
    }

    // ---- circle lifecycle -------------------------------------------------------------------------------------

    /**
     * Creates a circle. [requestedId] makes it safe to retry: the route derives it from the creator and
     * the request's idempotency key, so a retry after a crash between this commit and the recorded
     * outcome finds the circle it already made and answers with it, instead of making a second one.
     */
    suspend fun create(actor: UUID, displayName: String, kind: CircleKind, requestedId: UUID? = null): CircleOutcome<View> {
        val name = displayName.trim()
        if (name.isBlank()) return invalid("A circle needs a name")
        if (name.length > Circle.MAX_NAME_LENGTH) return invalid("That name is too long")
        val now = clock.instant()
        if (kind is CircleKind.Temporary && !kind.expiresAt.isAfter(now)) return invalid("A temporary circle must end in the future")
        return db.transaction { tx ->
            if (requestedId != null) {
                val creator = tx.queryOne("SELECT created_by FROM circles WHERE id = ?", requestedId) { it.getObject("created_by", UUID::class.java) }
                // Only ever the creator's own earlier attempt: the id is derived from their account and key.
                if (creator == actor) return@transaction CircleOutcome.Ok(view(tx, requestedId, actor, now))
            }
            val id = requestedId?.takeIf { tx.queryOne("SELECT 1 FROM circles WHERE id = ?", it) { true } == null } ?: UUID.randomUUID()
            val circle = Circle(CircleId(id.toString()), name, kind, AccountId(actor.toString()), now)
            CircleStore.insertCircle(tx, circle)
            CircleStore.upsertMembership(tx, Membership(circle.id, circle.createdBy, Role.Owner, MembershipState.Active, now, now))
            CircleStore.appendEvent(tx, id, "CircleCreated", actor, now)
            outbox.append(tx, "Circle", id.toString(), "CircleCreated", """{"circleId":"$id","actor":"$actor"}""")
            CircleOutcome.Ok(view(tx, id, actor, now))
        }
    }

    suspend fun rename(actor: UUID, circleId: UUID, displayName: String): CircleOutcome<View> {
        val name = displayName.trim()
        if (name.isBlank()) return invalid("A circle needs a name")
        if (name.length > Circle.MAX_NAME_LENGTH) return invalid("That name is too long")
        return mutate(actor, circleId, Action.UpdateCircle, Resource.CircleResource(CircleId(circleId.toString()))) { tx, ctx, now ->
            CircleStore.updateCircle(tx, ctx.circle!!.copy(displayName = name), now)
            CircleStore.appendEvent(tx, circleId, "CircleUpdated", actor, now)
            outbox.append(tx, "Circle", circleId.toString(), "CircleUpdated", """{"circleId":"$circleId","actor":"$actor"}""")
            CircleOutcome.Ok(Unit)
        }
    }

    suspend fun dissolve(actor: UUID, circleId: UUID): CircleOutcome<View> =
        mutate(actor, circleId, Action.DissolveCircle, Resource.CircleResource(CircleId(circleId.toString()))) { tx, ctx, now ->
            CircleStore.updateCircle(tx, ctx.circle!!.copy(lifecycle = CircleLifecycle.Dissolved), now)
            expireMemberships(tx, circleId, now)
            CircleStore.appendEvent(tx, circleId, "CircleDissolved", actor, now)
            outbox.append(tx, "Circle", circleId.toString(), "CircleDissolved", """{"circleId":"$circleId","actor":"$actor"}""")
            CircleOutcome.Ok(Unit)
        }

    /**
     * Deletes circles dissolved longer than [retention] ago, with their plans, messages, invitations and
     * history (2026-11-24). Nobody could see any of it, and it was kept for ever although the data
     * inventory said "until dissolved". Who viewed whose location stays: that record is the viewed
     * person's own (docs/adr/0051), and keeps only the gone circle's id.
     */
    suspend fun purgeDissolved(retention: java.time.Duration, limit: Int = 20): Int {
        val purged = db.transaction { tx ->
            CircleStore.dissolvedBefore(tx, clock.instant().minus(retention), limit).filter { CircleStore.deleteDissolved(tx, it) == 1 }
        }
        purged.forEach { log.info("circle.purged id={}", it) }
        return purged.size
    }

    /** Marks temporary circles whose end has passed. Expiry is effective at read time regardless; this records it and tells everyone. */
    suspend fun expireDue(limit: Int = 100): Int = db.transaction { tx ->
        val now = clock.instant()
        val due = CircleStore.circlesDueToExpire(tx, now, limit)
        for (circle in due) {
            val id = UUID.fromString(circle.id.value)
            CircleStore.getCircle(tx, id, forUpdate = true)
            CircleStore.updateCircle(tx, circle.copy(lifecycle = CircleLifecycle.Expired), now)
            expireMemberships(tx, id, now)
            CircleStore.appendEvent(tx, id, "CircleExpired", null, now)
            outbox.append(tx, "Circle", id.toString(), "CircleExpired", """{"circleId":"$id"}""")
        }
        due.size
    }

    // ---- membership -------------------------------------------------------------------------------------------

    suspend fun leave(actor: UUID, circleId: UUID): CircleOutcome<View> =
        mutate(actor, circleId, Action.LeaveCircle, Resource.CircleResource(CircleId(circleId.toString()))) { tx, ctx, now ->
            transition(tx, ctx.subjectMembership!!, MembershipState.Left, now)?.let { return@mutate it }
            CircleStore.appendEvent(tx, circleId, "MemberLeft", actor, now, member = actor)
            outbox.append(tx, "Circle", circleId.toString(), "MemberLeft", """{"circleId":"$circleId","member":"$actor"}""")
            CircleOutcome.Ok(Unit)
        }

    suspend fun confirm(actor: UUID, circleId: UUID, target: UUID): CircleOutcome<View> =
        mutate(actor, circleId, Action.ConfirmMember, Resource.CircleResource(CircleId(circleId.toString()))) { tx, _, now ->
            val membership = CircleStore.getMembership(tx, circleId, target) ?: return@mutate CircleOutcome.Err(CircleError.MembershipNotFound)
            if (membership.state != MembershipState.Pending) return@mutate CircleOutcome.Err(CircleError.InvalidMembershipTransition(membership.state, MembershipState.Active))
            transition(tx, membership, MembershipState.Active, now)?.let { return@mutate it }
            CircleStore.appendEvent(tx, circleId, "MemberConfirmed", actor, now, member = target)
            outbox.append(tx, "Circle", circleId.toString(), "MemberJoined", """{"circleId":"$circleId","member":"$target"}""")
            CircleOutcome.Ok(Unit)
        }

    suspend fun remove(actor: UUID, circleId: UUID, target: UUID): CircleOutcome<View> =
        mutate(actor, circleId, Action.RemoveMember, Resource.MemberResource(CircleId(circleId.toString()), AccountId(target.toString()))) { tx, ctx, now ->
            transition(tx, ctx.targetMembership!!, MembershipState.Removed, now)?.let { return@mutate it }
            CircleStore.appendEvent(tx, circleId, "MemberRemoved", actor, now, member = target)
            outbox.append(tx, "Circle", circleId.toString(), "MemberRemoved", """{"circleId":"$circleId","member":"$target","actor":"$actor"}""")
            CircleOutcome.Ok(Unit)
        }

    /** Owner-only, never *to* Owner: ownership moves only through [transferOwnership]. */
    suspend fun changeRole(actor: UUID, circleId: UUID, target: UUID, newRole: Role): CircleOutcome<View> {
        if (newRole == Role.Owner) return invalid("Use ownership transfer to make someone the owner")
        return mutate(actor, circleId, Action.ChangeMemberRole, Resource.MemberResource(CircleId(circleId.toString()), AccountId(target.toString()))) { tx, ctx, now ->
            val membership = ctx.targetMembership!!
            if (membership.role != newRole) {
                CircleStore.upsertMembership(tx, membership.copy(role = newRole, updatedAt = now))
                CircleStore.appendEvent(tx, circleId, "MemberRoleChanged", actor, now, member = target, roleFrom = membership.role, roleTo = newRole)
                outbox.append(tx, "Circle", circleId.toString(), "RoleChanged", """{"circleId":"$circleId","member":"$target","role":"${newRole.name}"}""")
            }
            CircleOutcome.Ok(Unit)
        }
    }

    /** Atomic: the target becomes Owner and the previous owner becomes Admin in one commit; the unique index guarantees one owner. */
    suspend fun transferOwnership(actor: UUID, circleId: UUID, target: UUID): CircleOutcome<View> =
        mutate(actor, circleId, Action.TransferOwnership, Resource.MemberResource(CircleId(circleId.toString()), AccountId(target.toString()))) { tx, ctx, now ->
            // Demote first: the partial unique index would refuse a second live owner.
            CircleStore.upsertMembership(tx, ctx.subjectMembership!!.copy(role = Role.Admin, updatedAt = now))
            CircleStore.upsertMembership(tx, ctx.targetMembership!!.copy(role = Role.Owner, updatedAt = now))
            CircleStore.appendEvent(tx, circleId, "OwnershipTransferred", actor, now, member = target)
            outbox.append(tx, "Circle", circleId.toString(), "OwnershipTransferred", """{"circleId":"$circleId","from":"$actor","to":"$target"}""")
            CircleOutcome.Ok(Unit)
        }

    // ---- invitations ------------------------------------------------------------------------------------------

    suspend fun invite(actor: UUID, circleId: UUID, recipient: UUID?, validFor: Duration = DEFAULT_VALIDITY): CircleOutcome<CreatedInvitation> {
        if (validFor.isNegative || validFor.isZero || validFor > MAX_VALIDITY) return invalid("Invitation validity must be between 1 second and 30 days")
        return db.transaction { tx ->
            val now = clock.instant()
            CircleStore.getCircle(tx, circleId, forUpdate = true) ?: return@transaction CircleOutcome.Err(CircleError.CircleNotFound)
            when (val auth = CircleAuthority.authorize(tx, actor, Action.InviteMember, Resource.CircleResource(CircleId(circleId.toString())), now)) {
                is CircleOutcome.Ok -> Unit
                is CircleOutcome.Err -> return@transaction auth
            }
            if (recipient != null) {
                if (recipient == actor) return@transaction invalid("You are already in this circle")
                if (tx.queryOne("SELECT 1 FROM accounts WHERE id = ?", recipient) { 1 } == null) return@transaction invalid("That person does not have a Cirava account")
                // Not from somebody the recipient blocked (policy B19, 2026-11-29); said without saying why.
                if (com.cirava.backend.trust.BlockStore.blocks(tx, recipient, actor)) return@transaction invalid("That person can't be invited right now")
                val existing = CircleStore.getMembership(tx, circleId, recipient)
                if (existing != null && !existing.state.isTerminal) return@transaction invalid("That person already has a place in this circle")
            }
            val token = Tokens.opaque()
            val row = InvitationRow(UUID.randomUUID(), circleId, actor, recipient, now, now.plus(validFor), InvitationState.Pending, 1, 0)
            CircleStore.insertInvitation(tx, row, Tokens.hash(token))
            if (recipient != null) {
                CircleStore.upsertMembership(tx, Membership(CircleId(circleId.toString()), AccountId(recipient.toString()), Role.Member, MembershipState.Invited, now, now))
            }
            CircleStore.appendEvent(tx, circleId, "InvitationCreated", actor, now, member = recipient, invitationId = row.id)
            outbox.append(tx, "Invitation", row.id.toString(), "InvitationCreated", """{"invitationId":"${row.id}","circleId":"$circleId","actor":"$actor"${recipient?.let { ",\"recipient\":\"$it\"" } ?: ""}}""")
            CircleOutcome.Ok(CreatedInvitation(row, token, view(tx, circleId, actor, now)))
        }
    }

    /** Redeems a token. Serialised on the invitation row, so a single-use link can be won by exactly one person. */
    suspend fun accept(actor: UUID, token: String): CircleOutcome<View> {
        if (token.length !in 16..256) return rejected(InvitationRejection.NotFound)
        return db.transaction { tx ->
            val now = clock.instant()
            val invitation = CircleStore.findInvitationByTokenHash(tx, Tokens.hash(token), forUpdate = true) ?: return@transaction rejected(InvitationRejection.NotFound)
            val circleId = invitation.circleId
            CircleStore.getCircle(tx, circleId, forUpdate = true) ?: return@transaction CircleOutcome.Err(CircleError.CircleNotFound)
            if (invitation.state != InvitationState.Pending) return@transaction rejected(InvitationRejection.NotPending)
            if (invitation.isExpiredAt(now)) {
                CircleStore.updateInvitation(tx, invitation.id, InvitationState.Expired, invitation.uses)
                return@transaction rejected(InvitationRejection.Expired)
            }
            if (invitation.uses >= invitation.maxUses) return@transaction rejected(InvitationRejection.Exhausted)
            if (invitation.recipient != null && invitation.recipient != actor) return@transaction rejected(InvitationRejection.WrongRecipient)
            val circle = CircleStore.getCircle(tx, circleId)!!
            if (!CircleLifecyclePolicy.isActive(circle, now)) return@transaction rejected(InvitationRejection.CircleNotActive)
            if (invitation.inviter == actor) return@transaction rejected(InvitationRejection.InviterCannotAccept)
            val existing = CircleStore.getMembership(tx, circleId, actor)
            if (existing != null && existing.state != MembershipState.Invited && !existing.state.isTerminal) return@transaction rejected(InvitationRejection.AlreadyMember)

            val uses = invitation.uses + 1
            val nextState = if (uses >= invitation.maxUses) InvitationState.Accepted else InvitationState.Pending
            if (nextState != invitation.state && !InvitationTransitions.canTransition(invitation.state, nextState)) {
                return@transaction CircleOutcome.Err(CircleError.InvalidInvitationTransition(invitation.state, nextState))
            }
            CircleStore.updateInvitation(tx, invitation.id, nextState, uses)

            val me = AccountId(actor.toString())
            val membership = if (invitation.recipient != null) {
                // Targeted: the inviter already chose this person. Invited → Pending → Active, joined now.
                val invited = existing?.takeIf { it.state == MembershipState.Invited } ?: Membership(circle.id, me, Role.Member, MembershipState.Invited, now, now)
                if (!MembershipTransitions.canTransition(invited.state, MembershipState.Pending)) return@transaction CircleOutcome.Err(CircleError.InvalidMembershipTransition(invited.state, MembershipState.Active))
                invited.copy(state = MembershipState.Active, since = now, updatedAt = now)
            } else {
                // Link: anyone could have followed it. Pending until someone who can invite confirms.
                Membership(circle.id, me, Role.Member, MembershipState.Pending, now, now)
            }
            CircleStore.upsertMembership(tx, membership)
            CircleStore.appendEvent(tx, circleId, "InvitationAccepted", actor, now, member = actor, invitationId = invitation.id, membershipState = membership.state)
            outbox.append(tx, "Invitation", invitation.id.toString(), "InvitationAccepted", """{"invitationId":"${invitation.id}","circleId":"$circleId","member":"$actor","state":"${membership.state.name}"}""")
            if (membership.state == MembershipState.Active) {
                outbox.append(tx, "Circle", circleId.toString(), "MemberJoined", """{"circleId":"$circleId","member":"$actor"}""")
            }
            CircleOutcome.Ok(view(tx, circleId, actor, now))
        }
    }

    suspend fun decline(actor: UUID, token: String): CircleOutcome<Unit> {
        if (token.length !in 16..256) return rejected(InvitationRejection.NotFound)
        return db.transaction { tx ->
            val now = clock.instant()
            val invitation = CircleStore.findInvitationByTokenHash(tx, Tokens.hash(token), forUpdate = true) ?: return@transaction rejected(InvitationRejection.NotFound)
            if (invitation.state != InvitationState.Pending) return@transaction rejected(InvitationRejection.NotPending)
            if (invitation.recipient != null && invitation.recipient != actor) return@transaction rejected(InvitationRejection.WrongRecipient)
            CircleStore.updateInvitation(tx, invitation.id, InvitationState.Declined, invitation.uses)
            invitation.recipient?.let { CircleStore.deleteInvitedMembership(tx, invitation.circleId, it) }
            CircleStore.appendEvent(tx, invitation.circleId, "InvitationDeclined", actor, now, invitationId = invitation.id)
            // The decliner is named so their other phones learn the invitation is gone (docs/adr/0036).
            outbox.append(tx, "Invitation", invitation.id.toString(), "InvitationDeclined", """{"invitationId":"${invitation.id}","circleId":"${invitation.circleId}","member":"$actor"}""")
            CircleOutcome.Ok(Unit)
        }
    }

    suspend fun revoke(actor: UUID, invitationId: UUID): CircleOutcome<View> = db.transaction { tx ->
        val now = clock.instant()
        val invitation = CircleStore.getInvitation(tx, invitationId, forUpdate = true) ?: return@transaction rejected(InvitationRejection.NotFound)
        val circleId = invitation.circleId
        CircleStore.getCircle(tx, circleId, forUpdate = true) ?: return@transaction CircleOutcome.Err(CircleError.CircleNotFound)
        val resource = Resource.InvitationResource(CircleId(circleId.toString()), InvitationId(invitationId.toString()), AccountId(invitation.inviter.toString()))
        when (val auth = CircleAuthority.authorize(tx, actor, Action.RevokeInvitation, resource, now)) {
            is CircleOutcome.Ok -> Unit
            is CircleOutcome.Err -> return@transaction auth
        }
        if (!InvitationTransitions.canTransition(invitation.state, InvitationState.Revoked)) {
            return@transaction CircleOutcome.Err(CircleError.InvalidInvitationTransition(invitation.state, InvitationState.Revoked))
        }
        CircleStore.updateInvitation(tx, invitationId, InvitationState.Revoked, invitation.uses)
        invitation.recipient?.let { CircleStore.deleteInvitedMembership(tx, circleId, it) }
        CircleStore.appendEvent(tx, circleId, "InvitationRevoked", actor, now, invitationId = invitationId)
        // A revoked targeted invitation names its recipient: their Invited standing just vanished and their phone must hear it.
        outbox.append(tx, "Invitation", invitationId.toString(), "InvitationRevoked", """{"invitationId":"$invitationId","circleId":"$circleId","actor":"$actor"${invitation.recipient?.let { ",\"recipient\":\"$it\"" } ?: ""}}""")
        CircleOutcome.Ok(view(tx, circleId, actor, now))
    }

    // ---- internals --------------------------------------------------------------------------------------------

    /** Locks the circle, authorizes, runs [body], returns the actor's fresh view — all in one transaction. */
    private suspend fun mutate(
        actor: UUID, circleId: UUID, action: Action, resource: Resource,
        body: (Tx, com.cirava.app.domain.permission.AuthorizationContext, Instant) -> CircleOutcome<Unit>
    ): CircleOutcome<View> = try {
        db.transaction { tx ->
            val now = clock.instant()
            CircleStore.getCircle(tx, circleId, forUpdate = true) ?: return@transaction CircleOutcome.Err(CircleError.CircleNotFound)
            val context = when (val auth = CircleAuthority.authorize(tx, actor, action, resource, now)) {
                is CircleOutcome.Ok -> auth.value
                is CircleOutcome.Err -> return@transaction auth
            }
            when (val result = body(tx, context, now)) {
                is CircleOutcome.Ok -> CircleOutcome.Ok(view(tx, circleId, actor, now))
                // A rule refused inside the body: nothing written so far may survive.
                is CircleOutcome.Err -> throw Refused(result.error)
            }
        }
    } catch (e: Refused) {
        CircleOutcome.Err(e.error)
    }

    private fun transition(tx: Tx, membership: Membership, to: MembershipState, now: Instant): CircleOutcome<Unit>? {
        if (!MembershipTransitions.canTransition(membership.state, to)) return CircleOutcome.Err(CircleError.InvalidMembershipTransition(membership.state, to))
        CircleStore.upsertMembership(tx, membership.copy(state = to, updatedAt = now))
        return null
    }

    private fun expireMemberships(tx: Tx, circleId: UUID, now: Instant) {
        CircleStore.memberships(tx, circleId).filter { !it.state.isTerminal }.forEach { m ->
            if (MembershipTransitions.canTransition(m.state, MembershipState.Expired)) {
                CircleStore.upsertMembership(tx, m.copy(state = MembershipState.Expired, updatedAt = now))
                CircleStore.appendEvent(tx, circleId, "MembershipExpired", null, now, member = UUID.fromString(m.accountId.value))
            }
        }
    }

    private fun <T> invalid(message: String): CircleOutcome<T> = CircleOutcome.Err(CircleError.InvalidInput(message))
    private fun <T> rejected(reason: InvitationRejection): CircleOutcome<T> = CircleOutcome.Err(CircleError.InvitationRejected(reason))

    /** Carries a rule's refusal out of a transaction so it rolls back; unwrapped by [mutate]. */
    class Refused(val error: CircleError) : RuntimeException("refused")

    companion object {
        val DEFAULT_VALIDITY: Duration = Duration.ofDays(7)
        val MAX_VALIDITY: Duration = Duration.ofDays(30)
    }
}
