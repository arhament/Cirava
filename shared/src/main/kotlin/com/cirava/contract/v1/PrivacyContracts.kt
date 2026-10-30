package com.cirava.contract.v1

import kotlinx.serialization.Serializable
import java.time.Instant

/**
 * What the server keeps about the person, per kind, with how long each kind is kept
 * (docs/adr/0051 decision 4). The counts are of rows that are theirs, read now.
 */
@Serializable
data class PrivacySummaryResponse(
    val sections: List<PrivacySectionDto>,
    /** Set while the account is waiting to be deleted. */
    @Serializable(InstantIso::class) val deletionScheduledFor: Instant? = null,
    @Serializable(InstantIso::class) val serverTime: Instant
)

@Serializable
data class PrivacySectionDto(
    /** The export's section name, so the screen and the downloaded file agree. */
    val key: String,
    val title: String,
    val count: Int,
    /** How long this kind is kept, in words the screen shows as they are. */
    val kept: String
)

object PrivacyLimits {
    const val EXPORTS_PER_HOUR = 5L
}
