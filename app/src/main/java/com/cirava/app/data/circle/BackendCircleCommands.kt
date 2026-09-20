package com.cirava.app.data.circle

import com.cirava.app.core.security.Secret
import com.cirava.app.data.identity.ApiResult
import com.cirava.app.data.identity.SessionAccess
import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleCommands
import com.cirava.app.domain.circle.CircleError
import com.cirava.app.domain.circle.CircleEvent
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.CircleKind
import com.cirava.app.domain.circle.CircleLifecycle
import com.cirava.app.domain.circle.CircleOutcome
import com.cirava.app.domain.circle.Invitation
import com.cirava.app.domain.circle.InvitationId
import com.cirava.app.domain.circle.InvitationRejection
import com.cirava.app.domain.circle.InvitationState
import com.cirava.app.domain.circle.InvitationToken
import com.cirava.app.domain.circle.Membership
import com.cirava.app.domain.circle.MembershipState
import com.cirava.app.domain.circle.Role
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AccountOutcome
import com.cirava.app.domain.permission.DenialReason
import com.cirava.contract.v1.ChangeRoleRequest
import com.cirava.contract.v1.CircleEventDto
import com.cirava.contract.v1.CircleReasons
import com.cirava.contract.v1.CircleView
import com.cirava.contract.v1.CreateCircleRequest
import com.cirava.contract.v1.CreateInvitationRequest
import com.cirava.contract.v1.InvitationTokenRequest
import com.cirava.contract.v1.RenameCircleRequest
import java.time.Clock
import java.util.UUID

/**
 * Circle commands over the server (docs/adr/0034): every change is asked of the
 * backend under a fresh idempotency key, and the answer — the circle as this person
 * now sees it — replaces the cache before the screen hears "done". The app decides
 * nothing here; a refusal comes back as the exact `CircleError` the server named, so
 * the copy the Phase 4 screens already have stays right.
 */
class BackendCircleCommands(
    private val api: CircleApi,
    private val session: SessionAccess,
    private val cache: CachedCircleRepository,
    private val clock: Clock
) : CircleCommands {

    private fun key() = UUID.randomUUID().toString()

    private suspend fun <T> run(call: suspend (Secret) -> ApiResult<T>): CircleOutcome<T> = when (val r = session.withAccess(call)) {
        is AccountOutcome.Ok -> CircleOutcome.Ok(r.value)
        AccountOutcome.Offline -> CircleOutcome.Err(CircleError.Unavailable)
        AccountOutcome.SignedOut -> CircleOutcome.Err(CircleError.Denied(DenialReason.NotAMember))
        is AccountOutcome.Failed -> CircleOutcome.Err(CircleError.InvalidInput(r.message))
    }

    /** The server's refusal, mapped one-to-one; anything unmapped is reported as it was said. */
    private fun refused(r: ApiResult.Refused): CircleError {
        val reason = r.reason ?: return CircleError.InvalidInput(r.message)
        return when {
            reason.startsWith(CircleReasons.DENIED_PREFIX) ->
                DenialReason.entries.firstOrNull { it.name == reason.removePrefix(CircleReasons.DENIED_PREFIX) }?.let { CircleError.Denied(it) } ?: CircleError.InvalidInput(r.message)
            reason.startsWith(CircleReasons.INVITATION_PREFIX) ->
                InvitationRejection.entries.firstOrNull { it.name == reason.removePrefix(CircleReasons.INVITATION_PREFIX) }?.let { CircleError.InvitationRejected(it) } ?: CircleError.InvalidInput(r.message)
            reason.startsWith(CircleReasons.MEMBERSHIP_TRANSITION_PREFIX) -> reason.removePrefix(CircleReasons.MEMBERSHIP_TRANSITION_PREFIX).split('>').let { p ->
                runCatching { CircleError.InvalidMembershipTransition(MembershipState.valueOf(p[0]), MembershipState.valueOf(p[1])) }.getOrElse { CircleError.InvalidInput(r.message) }
            }
            reason.startsWith(CircleReasons.INVITATION_TRANSITION_PREFIX) -> reason.removePrefix(CircleReasons.INVITATION_TRANSITION_PREFIX).split('>').let { p ->
                runCatching { CircleError.InvalidInvitationTransition(InvitationState.valueOf(p[0]), InvitationState.valueOf(p[1])) }.getOrElse { CircleError.InvalidInput(r.message) }
            }
            reason == CircleReasons.CIRCLE_NOT_FOUND -> CircleError.CircleNotFound
            reason == CircleReasons.MEMBERSHIP_NOT_FOUND -> CircleError.MembershipNotFound
            else -> CircleError.InvalidInput(r.message)
        }
    }

    /** Runs a mutation and applies the returned view to the cache; the outcome carries the view. */
    private suspend fun mutate(actor: AccountId, call: suspend (Secret) -> ApiResult<CircleView>): CircleOutcome<CircleView> {
        val outcome = session.withAccess { token ->
            when (val r = call(token)) {
                is ApiResult.Ok -> r
                is ApiResult.Refused -> if (r.status == 401) r else ApiResult.Ok(Refusal(refused(r)))
                is ApiResult.Unreachable -> r
            }
        }
        return when (outcome) {
            is AccountOutcome.Ok -> when (val v = outcome.value) {
                is Refusal -> CircleOutcome.Err(v.error)
                is CircleView -> { cache.applyView(actor, v.toServerView(), clock.instant()); CircleOutcome.Ok(v) }
                else -> CircleOutcome.Err(CircleError.InvalidInput("Unexpected answer"))
            }
            AccountOutcome.Offline -> CircleOutcome.Err(CircleError.Unavailable)
            AccountOutcome.SignedOut -> CircleOutcome.Err(CircleError.Denied(DenialReason.NotAMember))
            is AccountOutcome.Failed -> CircleOutcome.Err(CircleError.InvalidInput(outcome.message))
        }
    }

    /** A server refusal smuggled through the generic access path as a value, so a 4xx that is not about the session is not a verdict. */
    private class Refusal(val error: CircleError)

    override suspend fun create(actor: AccountId, displayName: String, kind: CircleKind): CircleOutcome<Circle> {
        val request = CreateCircleRequest(displayName.trim(), if (kind is CircleKind.Temporary) "Temporary" else "Permanent", (kind as? CircleKind.Temporary)?.expiresAt)
        val k = key()
        return mutate(actor) { t -> api.create(t, k, request).map { it.view } }.map { it.circle.toDomain() }
    }

    override suspend fun rename(actor: AccountId, circleId: CircleId, displayName: String): CircleOutcome<Circle> {
        val k = key()
        return mutate(actor) { t -> api.rename(t, k, circleId.value, RenameCircleRequest(displayName.trim())).map { it.view } }.map { it.circle.toDomain() }
    }

    override suspend fun dissolve(actor: AccountId, circleId: CircleId): CircleOutcome<Unit> { val k = key(); return mutate(actor) { t -> api.dissolve(t, k, circleId.value).map { it.view } }.map { } }
    override suspend fun leave(actor: AccountId, circleId: CircleId): CircleOutcome<Unit> { val k = key(); return mutate(actor) { t -> api.leave(t, k, circleId.value).map { it.view } }.map { } }
    override suspend fun confirm(actor: AccountId, circleId: CircleId, target: AccountId): CircleOutcome<Unit> { val k = key(); return mutate(actor) { t -> api.confirm(t, k, circleId.value, target.value).map { it.view } }.map { } }
    override suspend fun remove(actor: AccountId, circleId: CircleId, target: AccountId): CircleOutcome<Unit> { val k = key(); return mutate(actor) { t -> api.remove(t, k, circleId.value, target.value).map { it.view } }.map { } }
    override suspend fun changeRole(actor: AccountId, circleId: CircleId, target: AccountId, role: Role): CircleOutcome<Unit> {
        if (role == Role.Owner) return CircleOutcome.Err(CircleError.InvalidInput("Use ownership transfer to make someone the owner"))
        val k = key(); return mutate(actor) { t -> api.changeRole(t, k, circleId.value, target.value, ChangeRoleRequest(role.name)).map { it.view } }.map { }
    }
    override suspend fun transferOwnership(actor: AccountId, circleId: CircleId, target: AccountId): CircleOutcome<Unit> { val k = key(); return mutate(actor) { t -> api.transferOwnership(t, k, circleId.value, target.value).map { it.view } }.map { } }

    override suspend fun createInvitationLink(actor: AccountId, circleId: CircleId): CircleOutcome<Invitation> {
        val k = key()
        var token: String? = null
        var created: String? = null
        val outcome = mutate(actor) { t ->
            api.invite(t, k, circleId.value, CreateInvitationRequest(null)).map { r -> token = r.token; created = r.invitation.invitationId; r.view }
        }
        return outcome.map { view ->
            val id = InvitationId(created!!)
            val secret = InvitationToken.fromExposed(token!!)
            cache.rememberToken(id, secret)
            view.invitations.first { it.invitationId == id.value }.toDomain().copy(token = secret)
        }
    }

    override suspend fun revokeInvitation(actor: AccountId, invitationId: InvitationId): CircleOutcome<Unit> =
        mutate(actor) { t -> api.revoke(t, invitationId.value).map { it.view } }.map { }

    override suspend fun join(actor: AccountId, token: InvitationToken): CircleOutcome<Membership> {
        val k = key()
        return mutate(actor) { t -> api.accept(t, k, InvitationTokenRequest(token.expose())).map { it.view } }
            .map { view -> view.memberships.first { it.accountId == actor.value }.toDomain() }
    }

    /** Expiry is the server's to record; the cache already shows it, because the server computes lifecycle at read time. */
    override suspend fun reconcileExpiry(circleId: CircleId): CircleOutcome<Circle> =
        cache.getCircle(circleId)?.let { CircleOutcome.Ok(it) } ?: CircleOutcome.Err(CircleError.CircleNotFound)

    // ---- mapping ------------------------------------------------------------------------------------------------

    private fun <T, R> ApiResult<T>.map(f: (T) -> R): ApiResult<R> = when (this) {
        is ApiResult.Ok -> ApiResult.Ok(f(value))
        is ApiResult.Refused -> this
        is ApiResult.Unreachable -> this
    }

    private inline fun <T, R> CircleOutcome<T>.map(f: (T) -> R): CircleOutcome<R> = when (this) {
        is CircleOutcome.Ok -> CircleOutcome.Ok(f(value))
        is CircleOutcome.Err -> this
    }

    companion object {
        fun com.cirava.contract.v1.CircleDto.toDomain() = Circle(
            id = CircleId(circleId), displayName = displayName,
            kind = if (kind == "Temporary") CircleKind.Temporary(expiresAt!!) else CircleKind.Permanent,
            createdBy = AccountId(createdBy), createdAt = createdAt,
            lifecycle = CircleLifecycle.entries.firstOrNull { it.name == lifecycle } ?: CircleLifecycle.Active
        )

        fun com.cirava.contract.v1.MembershipDto.toDomain() = Membership(CircleId(circleId), AccountId(accountId), Role.valueOf(role), MembershipState.valueOf(state), since, updatedAt)

        fun com.cirava.contract.v1.InvitationDto.toDomain() = Invitation(
            InvitationId(invitationId), CircleId(circleId), AccountId(inviter), recipient?.let(::AccountId),
            InvitationToken.fromExposed(CircleCache.UNKNOWN_TOKEN), createdAt, expiresAt, InvitationState.valueOf(state), maxUses, uses
        )

        /** Server history into the app's own event types; kinds this version does not know are ignored, never guessed. */
        fun CircleEventDto.toDomain(circleKind: CircleKind): CircleEvent? {
            val c = CircleId(circleId)
            val actor = this.actor?.let(::AccountId)
            val member = this.member?.let(::AccountId)
            val invitation = invitationId?.let(::InvitationId)
            return when (kind) {
                "CircleCreated" -> actor?.let { CircleEvent.CircleCreated(c, it, at, circleKind) }
                "CircleUpdated" -> actor?.let { CircleEvent.CircleUpdated(c, it, at) }
                "CircleDissolved" -> actor?.let { CircleEvent.CircleDissolved(c, it, at) }
                "CircleExpired" -> CircleEvent.CircleExpired(c, at)
                "InvitationCreated" -> if (actor != null && invitation != null) CircleEvent.InvitationCreated(c, actor, at, invitation, member) else null
                "InvitationAccepted" -> if (actor != null && invitation != null) CircleEvent.InvitationAccepted(c, actor, at, invitation, membershipState?.let { MembershipState.valueOf(it) } ?: MembershipState.Pending) else null
                "InvitationDeclined" -> if (actor != null && invitation != null) CircleEvent.InvitationDeclined(c, actor, at, invitation) else null
                "InvitationRevoked" -> if (actor != null && invitation != null) CircleEvent.InvitationRevoked(c, actor, at, invitation) else null
                "MemberConfirmed" -> if (actor != null && member != null) CircleEvent.MemberConfirmed(c, actor, at, member) else null
                "MemberRoleChanged" -> if (actor != null && member != null && roleFrom != null && roleTo != null) CircleEvent.MemberRoleChanged(c, actor, at, member, Role.valueOf(roleFrom!!), Role.valueOf(roleTo!!)) else null
                "OwnershipTransferred" -> if (actor != null && member != null) CircleEvent.OwnershipTransferred(c, actor, at, member) else null
                "MemberRemoved" -> if (actor != null && member != null) CircleEvent.MemberRemoved(c, actor, at, member) else null
                "MemberLeft" -> actor?.let { CircleEvent.MemberLeft(c, it, at) }
                "MembershipExpired" -> member?.let { CircleEvent.MembershipExpired(c, at, it) }
                // Consent lines from the location cloud (docs/adr/0038): the Phase 7 pipeline already knows these kinds.
                "LocationShareGranted" -> if (actor != null && member != null) CircleEvent.LocationShareGranted(c, actor, at, member, null) else null
                "LocationShareRevoked" -> if (actor != null && member != null) CircleEvent.LocationShareRevoked(c, actor, at, member) else null
                else -> null
            }
        }

        fun CircleView.toServerView(): CachedCircleRepository.ServerView {
            val circle = this.circle.toDomain()
            return CachedCircleRepository.ServerView(
                circle = circle,
                memberships = memberships.map { it.toDomain() },
                invitations = invitations.map { it.toDomain() },
                events = events.mapNotNull { dto -> dto.toDomain(circle.kind)?.let { dto.eventId to it } }
            )
        }
    }
}
