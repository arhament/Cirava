package com.cirava.app.domain.location.share

import com.cirava.app.domain.circle.CircleError
import com.cirava.app.domain.circle.CircleEvent
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.CircleLifecyclePolicy
import com.cirava.app.domain.circle.CircleOutcome
import com.cirava.app.domain.circle.CircleRepository
import com.cirava.app.domain.circle.MembershipState
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.permission.Action
import com.cirava.app.domain.permission.AuthorizationContext
import com.cirava.app.domain.permission.Decision
import com.cirava.app.domain.permission.DenialReason
import com.cirava.app.domain.permission.PermissionEvaluator
import com.cirava.app.domain.permission.Resource
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import java.time.Clock
import java.util.UUID
import javax.inject.Inject
import kotlin.time.Duration
import kotlin.time.toJavaDuration

/** Someone who can currently see a person's location, and on what terms. */
data class Viewer(
    val account: AccountId,
    val circleId: CircleId,
    val grant: LocationShareGrant
)

/**
 * The consent boundary for location. Answers, for any person: who can see me, why,
 * until when, and can I stop it — and, for any pair, may this subject view that target.
 *
 * Rules that hold here and nowhere weaker:
 * - Only the granter creates a grant; only the granter revokes it. Owners and admins
 *   have no say in someone else's consent.
 * - A grant needs both people to be *active* members of an *active* circle at the
 *   moment it is used, not only when it was made. Removal, leaving, expiry and
 *   dissolution all end visibility on the next evaluation without touching the grant.
 * - Granting is idempotent: an effective grant is returned, never duplicated.
 *
 * Everything here is local and in-memory. The backend will be the authority for
 * grants, and every view must be recorded there (ADR 0003).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LocationSharingService @Inject constructor(
    private val circles: CircleRepository,
    private val grants: LocationShareRepository,
    private val clock: Clock
) {

    suspend fun grant(
        actor: AccountId,
        circleId: CircleId,
        recipient: AccountId,
        validFor: Duration? = null
    ): CircleOutcome<LocationShareGrant> {
        if (actor == recipient) return CircleOutcome.Err(CircleError.InvalidInput("You can't share your location with yourself."))
        if (validFor != null && validFor <= Duration.ZERO) return CircleOutcome.Err(CircleError.InvalidInput("Sharing must last for some time."))
        val now = clock.instant()
        val circle = circles.getCircle(circleId) ?: return CircleOutcome.Err(CircleError.CircleNotFound)
        if (!CircleLifecyclePolicy.isActive(circle, now)) return CircleOutcome.Err(CircleError.Denied(DenialReason.CircleNotActive))
        val mine = circles.getMembership(circleId, actor)
            ?: return CircleOutcome.Err(CircleError.Denied(DenialReason.NotAMember))
        if (mine.state != MembershipState.Active) return CircleOutcome.Err(CircleError.Denied(DenialReason.MembershipNotActive))
        val theirs = circles.getMembership(circleId, recipient)
            ?: return CircleOutcome.Err(CircleError.Denied(DenialReason.TargetNotFound))
        if (theirs.state != MembershipState.Active) return CircleOutcome.Err(CircleError.Denied(DenialReason.TargetNotActiveMember))

        grants.findGrant(circleId, actor, recipient)?.let { existing ->
            if (GrantPolicy.isEffective(existing, now)) return CircleOutcome.Ok(existing)
        }
        val grant = LocationShareGrant(
            id = GrantId(UUID.randomUUID().toString()),
            granter = actor,
            recipient = recipient,
            circleId = circleId,
            scope = LocationShareScope.Continuous,
            createdAt = now,
            expiresAt = validFor?.let { now.plus(it.toJavaDuration()) },
            state = GrantState.Granted
        )
        grants.saveGrant(grant)
        circles.appendEvent(CircleEvent.LocationShareGranted(circleId, actor, now, recipient, grant.expiresAt))
        return CircleOutcome.Ok(grant)
    }

    suspend fun revoke(actor: AccountId, grantId: GrantId): CircleOutcome<LocationShareGrant> {
        val grant = grants.getGrant(grantId) ?: return CircleOutcome.Err(CircleError.GrantNotFound)
        // Consent belongs to the person who gave it. No role, including owner, revokes it for them.
        if (grant.granter != actor) return CircleOutcome.Err(CircleError.Denied(DenialReason.NotTheGranter))
        val now = clock.instant()
        if (grant.state == GrantState.Revoked) return CircleOutcome.Ok(grant)
        val revoked = grant.copy(state = GrantState.Revoked, revokedAt = now)
        grants.saveGrant(revoked)
        circles.appendEvent(CircleEvent.LocationShareRevoked(grant.circleId, actor, now, grant.recipient))
        return CircleOutcome.Ok(revoked)
    }

    /**
     * The full authorization question: may [subject] view [target]'s location under
     * [circleId] right now? Assembles the context and asks the evaluator, so the
     * decision carries its reason.
     */
    suspend fun authorizeView(subject: AccountId, target: AccountId, circleId: CircleId): Decision {
        val now = clock.instant()
        val circle = circles.getCircle(circleId) ?: return Decision.Denied(DenialReason.ResourceMismatch)
        val context = AuthorizationContext(
            circle = circle,
            subjectMembership = circles.getMembership(circleId, subject),
            targetMembership = circles.getMembership(circleId, target),
            now = now,
            locationGrant = grants.findGrant(circleId, target, subject)
        )
        return PermissionEvaluator.evaluate(subject, Action.ViewLocation, Resource.MemberResource(circleId, target), context)
    }

    /**
     * Who can see [account] right now. Live: re-evaluates as grants, memberships and
     * circles change. This is the answer behind "who can see me" and it is never
     * cached — a revocation or a removal is reflected on the next emission.
     */
    fun whoCanSeeMe(account: AccountId): Flow<List<Viewer>> =
        grants.observeGrantsBy(account).flatMapLatest { list -> viewers(list) { it.recipient } }

    /** The mirror question. Symmetry is visible, not assumed. */
    fun whoCanISee(account: AccountId): Flow<List<Viewer>> =
        grants.observeGrantsTo(account).flatMapLatest { list -> viewers(list) { it.granter } }

    private fun viewers(list: List<LocationShareGrant>, other: (LocationShareGrant) -> AccountId): Flow<List<Viewer>> {
        if (list.isEmpty()) return flowOf(emptyList())
        val perGrant = list.map { grant ->
            combine(circles.observeCircle(grant.circleId), circles.observeMemberships(grant.circleId)) { circle, members ->
                val now = clock.instant()
                val bothActive = circle != null &&
                    CircleLifecyclePolicy.isActive(circle, now) &&
                    members.any { it.accountId == grant.granter && it.state == MembershipState.Active } &&
                    members.any { it.accountId == grant.recipient && it.state == MembershipState.Active }
                if (bothActive && GrantPolicy.isEffective(grant, now)) Viewer(other(grant), grant.circleId, grant) else null
            }
        }
        return combine(perGrant) { it.filterNotNull() }
    }
}
