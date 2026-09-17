package com.cirava.app.domain.driving

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.permission.DenialReason
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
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

/**
 * Storage boundary. Whatever backs it keeps the record under device-bound
 * encryption, writes atomically, fails closed on corruption and applies
 * [DrivingRetentionPolicy]. Local in Phase 9: this phone's record only.
 */
interface DrivingRepository {
    val status: StateFlow<DrivingStoreStatus>
    val record: Flow<DrivingRecord>

    suspend fun get(): DrivingRecord

    /** Throws [DrivingStorageException] when the store is unavailable; nothing changes then. */
    suspend fun update(transform: (DrivingRecord) -> DrivingRecord)

    suspend fun appendEvent(event: DrivingEvent)
    val events: Flow<DrivingEvent>

    suspend fun reset()
}

class DrivingStorageException(cause: Throwable? = null) : Exception("Driving storage is unavailable", cause)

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

/**
 * Where interaction facts come from. The Android implementation registers a screen
 * receiver only while collecting and unregisters it when collection stops; the
 * domain sees a stream of kinds and nothing else.
 */
interface DeviceInteractionSource {
    fun interactions(): Flow<InteractionKind>
}

/**
 * The boundary a backend fills in: carrying driving state to the phones of the
 * people a grant allows, and a remote "X is driving" back. **No implementation and no
 * binding** — there is no server and no push (docs/adr/0024). Nothing here is
 * simulated by a second local account or a copied screen.
 */
interface DrivingSyncGateway {
    suspend fun publish(session: DrivingSession, audience: Set<AccountId>)
}
