package com.cirava.app.domain.location.share

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import java.time.Instant

@JvmInline
value class GrantId(val value: String)

/**
 * What a grant lets the recipient see. Only the scope with an implementable contract
 * exists; `CurrentOnly`, `TripOnly` and `EmergencyOnly` are named in `docs/adr/0012`
 * and arrive with the features that consume them.
 */
enum class LocationShareScope {
    /** The recipient may view the granter's location whenever the grant is effective. */
    Continuous
}

enum class GrantState {
    Granted,
    Expired,
    Revoked;

    val isTerminal: Boolean get() = this != Granted
}

/**
 * Explicit consent, from one person to one other person, inside one circle.
 *
 * This is the object membership is *not*: being in a circle together says nothing
 * about location. A grant is created by the granter, can only be revoked by the
 * granter, expires on its own if given a bound, and is consulted by the permission
 * evaluator on every `ViewLocation` decision — no role stands in for it.
 */
data class LocationShareGrant(
    val id: GrantId,
    val granter: AccountId,
    val recipient: AccountId,
    val circleId: CircleId,
    val scope: LocationShareScope,
    val createdAt: Instant,
    val expiresAt: Instant?,
    val state: GrantState,
    val revokedAt: Instant? = null
) {
    init {
        require(granter != recipient) { "a person cannot grant location to themselves" }
        require(expiresAt == null || expiresAt.isAfter(createdAt)) { "expiresAt must be after createdAt" }
        require((state == GrantState.Revoked) == (revokedAt != null)) { "revokedAt must accompany Revoked and nothing else" }
    }

    fun isExpiredAt(now: Instant): Boolean = expiresAt != null && !now.isBefore(expiresAt)
}

/**
 * Expiry is computed, never scheduled. A grant past its end is expired the instant
 * anyone looks at it, even if no code ran to say so.
 */
object GrantPolicy {
    fun evaluate(grant: LocationShareGrant, now: Instant): GrantState = when {
        grant.state == GrantState.Revoked -> GrantState.Revoked
        grant.state == GrantState.Expired || grant.isExpiredAt(now) -> GrantState.Expired
        else -> GrantState.Granted
    }

    fun isEffective(grant: LocationShareGrant, now: Instant): Boolean = evaluate(grant, now) == GrantState.Granted
}
