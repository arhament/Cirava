package com.cirava.app.domain.navigation

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import java.time.Instant

@JvmInline
value class TripGrantId(val value: String) {
    init {
        require(value.isNotBlank()) { "TripGrantId must not be blank" }
    }
}

enum class TripGrantState {
    Granted,
    Expired,
    Revoked;

    val isTerminal: Boolean get() = this != Granted
}

/**
 * "The active members of this circle may see **this** trip." One person, one circle, one
 * trip, role-blind, revocable, optionally expiring — the location-sharing philosophy
 * (ADR 0012) applied to a journey (docs/adr/0043).
 *
 * The grant is deliberately **per trip**, not per circle: a trip discloses a destination,
 * which is strictly more than a current position, and someone who is willing to be
 * followed to the shop on Tuesday has not agreed to be followed everywhere afterwards.
 * For the same reason a `LocationShareGrant` does **not** imply this one, and this one
 * does not imply a location grant: they are separate answers to separate questions.
 */
data class TripShareGrant(
    val id: TripGrantId,
    val granter: AccountId,
    val circleId: CircleId,
    val tripId: TripId,
    val createdAt: Instant,
    val expiresAt: Instant?,
    val state: TripGrantState = TripGrantState.Granted,
    val revokedAt: Instant? = null
) {
    init {
        require(expiresAt == null || expiresAt.isAfter(createdAt)) { "expiresAt must be after createdAt" }
        require((state == TripGrantState.Revoked) == (revokedAt != null)) { "revokedAt accompanies Revoked and nothing else" }
    }

    fun isExpiredAt(now: Instant): Boolean = expiresAt != null && !now.isBefore(expiresAt)

    override fun toString(): String =
        "TripShareGrant(id=${id.value}, circleId=${circleId.value}, tripId=${tripId.value}, state=$state)"
}

/** Derives the effective state from the clock, so expiry needs no timer. */
object TripGrantPolicy {
    fun evaluate(grant: TripShareGrant, now: Instant): TripGrantState = when {
        grant.state == TripGrantState.Revoked -> TripGrantState.Revoked
        grant.state == TripGrantState.Expired || grant.isExpiredAt(now) -> TripGrantState.Expired
        else -> TripGrantState.Granted
    }

    fun isEffective(grant: TripShareGrant, now: Instant): Boolean = evaluate(grant, now) == TripGrantState.Granted
}
