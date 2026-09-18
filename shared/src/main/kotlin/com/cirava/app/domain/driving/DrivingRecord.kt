package com.cirava.app.domain.driving

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.permission.DenialReason
import java.time.Duration
import java.time.Instant

/** The one real switch: whether interaction facts are counted during a session at all. */
data class DrivingPreferences(
    val distractionAwareness: Boolean = true
) {
    companion object {
        val Default = DrivingPreferences()
    }
}

/**
 * Minimum retention: the active session, and ended ones for a week, at most a few.
 * Applied on every load and write. What is kept is a summary; there is no route to
 * keep (docs/adr/0025). INITIAL DEFAULTS — SUBJECT TO UX VALIDATION.
 */
data class DrivingRetentionPolicy(
    val keepEndedFor: Duration = Duration.ofDays(7),
    val maxSessions: Int = 20
) {
    init {
        require(!keepEndedFor.isNegative && maxSessions >= 1)
    }

    fun apply(sessions: List<DrivingSession>, now: Instant): List<DrivingSession> {
        val cutoff = now.minus(keepEndedFor)
        return sessions
            .filter { it.state == DrivingSessionState.Active || !it.endedAt!!.isBefore(cutoff) }
            .sortedByDescending { it.startedAt }
            .take(maxSessions)
    }

    companion object {
        val InitialDefaults = DrivingRetentionPolicy()
    }
}

/** The audit stream: identifiers and times only. */
sealed interface DrivingEvent {
    val subject: AccountId
    val at: Instant

    data class SessionStarted(override val subject: AccountId, override val at: Instant, val sessionId: DrivingSessionId) : DrivingEvent
    data class SessionEnded(override val subject: AccountId, override val at: Instant, val sessionId: DrivingSessionId, val state: DrivingSessionState) : DrivingEvent
    data class ShareGranted(override val subject: AccountId, override val at: Instant, val circleId: CircleId, val grantId: DrivingGrantId) : DrivingEvent
    data class ShareRevoked(override val subject: AccountId, override val at: Instant, val circleId: CircleId, val grantId: DrivingGrantId) : DrivingEvent
}

sealed interface DrivingStoreStatus {
    data object Loading : DrivingStoreStatus
    data object Ready : DrivingStoreStatus
    data object Corrupt : DrivingStoreStatus
    data object KeyUnavailable : DrivingStoreStatus
}

/** Everything persisted, as one record. */
data class DrivingRecord(
    val sessions: List<DrivingSession> = emptyList(),
    val grants: List<DrivingShareGrant> = emptyList(),
    val preferences: DrivingPreferences = DrivingPreferences.Default
) {
    companion object {
        val Empty = DrivingRecord()
    }
}

sealed interface DrivingError {
    data object SessionNotFound : DrivingError
    data object SessionAlreadyActive : DrivingError
    data object GrantNotFound : DrivingError
    data class Denied(val reason: DenialReason) : DrivingError
    data class InvalidTransition(val from: DrivingSessionState, val to: DrivingSessionState) : DrivingError
    data object StorageUnavailable : DrivingError
}

sealed interface DrivingOutcome<out T> {
    data class Ok<T>(val value: T) : DrivingOutcome<T>
    data class Err(val error: DrivingError) : DrivingOutcome<Nothing>

    val isOk: Boolean get() = this is Ok
}

fun <T> DrivingOutcome<T>.getOrNull(): T? = (this as? DrivingOutcome.Ok)?.value
fun <T> DrivingOutcome<T>.errorOrNull(): DrivingError? = (this as? DrivingOutcome.Err)?.error

/** The two interaction facts Cirava can observe without any permission (docs/adr/0026). */
enum class InteractionKind {
    /** Cirava itself came to the foreground. Certain. */
    AppOpened,

    /** The screen was turned on. Observed only while the process is alive; best-effort. */
    ScreenOn
}
