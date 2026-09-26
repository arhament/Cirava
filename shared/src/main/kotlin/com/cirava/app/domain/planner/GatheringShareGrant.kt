package com.cirava.app.domain.planner

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import java.time.Instant

@JvmInline
value class GatheringGrantId(val value: String) {
    init {
        require(value.isNotBlank()) { "GatheringGrantId must not be blank" }
    }
}

enum class GatheringGrantState {
    Granted,
    Expired,
    Revoked;

    val isTerminal: Boolean get() = this != Granted
}

/**
 * "The people at this gathering may see whether I'm on my way to **it**."
 *
 * The same shape as `LocationShareGrant` (ADR 0012), `DrivingShareGrant` (0025) and
 * `TripShareGrant` (0043), for the same reason: one person, one circle, one object,
 * role-blind, revocable, optionally expiring.
 *
 * It is **per gathering** because attending something is not agreeing to be followed to
 * it. Somebody willing to let the family see them approach Friday's dinner has not agreed
 * to be tracked to next month's appointment, and a grant for one gathering therefore
 * opens no other — the rule checks the id, it does not trust the caller's lookup.
 *
 * Neither does any other grant substitute for this one. A `LocationShareGrant` says where
 * a person is; this says whether they are on their way somewhere specific. They answer
 * different questions and are given separately.
 */
data class GatheringShareGrant(
    val id: GatheringGrantId,
    val granter: AccountId,
    val circleId: CircleId,
    val gatheringId: GatheringId,
    val createdAt: Instant,
    val expiresAt: Instant?,
    val state: GatheringGrantState = GatheringGrantState.Granted,
    val revokedAt: Instant? = null
) {
    init {
        require(expiresAt == null || expiresAt.isAfter(createdAt)) { "expiresAt must be after createdAt" }
        require((state == GatheringGrantState.Revoked) == (revokedAt != null)) {
            "revokedAt accompanies Revoked and nothing else"
        }
    }

    fun isExpiredAt(now: Instant): Boolean = expiresAt != null && !now.isBefore(expiresAt)

    override fun toString(): String =
        "GatheringShareGrant(id=${id.value}, circleId=${circleId.value}, gatheringId=${gatheringId.value}, state=$state)"
}

/**
 * Derives the effective state from the clock, so expiry needs no timer and no sweeper: a
 * grant that has run out stops working at the next read, not at the next cleanup job.
 */
object GatheringGrantPolicy {
    fun evaluate(grant: GatheringShareGrant, now: Instant): GatheringGrantState = when {
        grant.state == GatheringGrantState.Revoked -> GatheringGrantState.Revoked
        grant.state == GatheringGrantState.Expired || grant.isExpiredAt(now) -> GatheringGrantState.Expired
        else -> GatheringGrantState.Granted
    }

    fun isEffective(grant: GatheringShareGrant, now: Instant): Boolean =
        evaluate(grant, now) == GatheringGrantState.Granted

    /**
     * The end a share should default to when someone turns it on for a gathering: the
     * gathering's own end, plus a short grace so an arrival just after the scheduled
     * finish still registers. Sharing that outlives the occasion is exactly what Cirava
     * exists not to do.
     */
    fun defaultExpiry(window: TimeWindow): Instant =
        (window.endsAt ?: window.startsAt.plus(TimeWindow.OPEN_ENDED_GRACE)).plus(ARRIVAL_GRACE)

    private val ARRIVAL_GRACE: java.time.Duration = java.time.Duration.ofMinutes(30)
}
