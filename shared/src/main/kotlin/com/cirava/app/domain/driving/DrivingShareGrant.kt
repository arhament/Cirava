package com.cirava.app.domain.driving

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import java.time.Instant

@JvmInline
value class DrivingGrantId(val value: String) {
    init {
        require(value.isNotBlank()) { "DrivingGrantId must not be blank" }
    }
}

enum class DrivingGrantState {
    Granted,
    Expired,
    Revoked;

    val isTerminal: Boolean get() = this != Granted
}

/**
 * "The active members of this circle may see that I am driving." One person, one
 * circle, role-blind, revocable, optionally expiring — the location-sharing
 * philosophy (ADR 0012) applied to a different fact. A driving grant says nothing
 * about position: where the person is remains `LocationShareGrant`'s decision
 * (docs/adr/0025).
 */
data class DrivingShareGrant(
    val id: DrivingGrantId,
    val granter: AccountId,
    val circleId: CircleId,
    val createdAt: Instant,
    val expiresAt: Instant?,
    val state: DrivingGrantState = DrivingGrantState.Granted,
    val revokedAt: Instant? = null
) {
    init {
        require(expiresAt == null || expiresAt.isAfter(createdAt)) { "expiresAt must be after createdAt" }
        require((state == DrivingGrantState.Revoked) == (revokedAt != null)) { "revokedAt accompanies Revoked and nothing else" }
    }

    fun isExpiredAt(now: Instant): Boolean = expiresAt != null && !now.isBefore(expiresAt)
}

/** Derives the effective state from the clock, so expiry needs no timer. */
object DrivingGrantPolicy {
    fun evaluate(grant: DrivingShareGrant, now: Instant): DrivingGrantState = when {
        grant.state == DrivingGrantState.Revoked -> DrivingGrantState.Revoked
        grant.state == DrivingGrantState.Expired || grant.isExpiredAt(now) -> DrivingGrantState.Expired
        else -> DrivingGrantState.Granted
    }

    fun isEffective(grant: DrivingShareGrant, now: Instant): Boolean = evaluate(grant, now) == DrivingGrantState.Granted
}
