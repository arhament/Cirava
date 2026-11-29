package com.cirava.contract.v1

import kotlinx.serialization.Serializable

/**
 * Blocking (docs/security/blocking-policy.md, approved 2026-11-29). Server-authoritative: the phone only shows what
 * the server decided. The blocked person is never told; refusals they meet use [MessagingReasons.PERSON_UNAVAILABLE].
 */
@Serializable
data class BlockRequest(val accountId: String)

/** [stoppedSharingIn]: how many of the blocker's location grants to that person this block ended (policy B9). */
@Serializable
data class BlockResponse(val accountId: String, val blocked: Boolean, val stoppedSharingIn: Int = 0)

/** A person this account blocked. [displayName] only while this account may still see it. */
@Serializable
data class BlockedPersonDto(val accountId: String, val displayName: String? = null, @Serializable(InstantIso::class) val since: java.time.Instant)

@Serializable
data class BlockedPeopleResponse(val people: List<BlockedPersonDto>)

object BlockReasons {
    const val BLOCK_INVALID = "BlockInvalid"
    const val BLOCK_TARGET_NOT_FOUND = "BlockTargetNotFound"
}
