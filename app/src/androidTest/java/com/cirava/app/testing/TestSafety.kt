package com.cirava.app.testing

import com.cirava.app.domain.circle.service.CircleAuthorization
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.notification.AppForegroundState
import com.cirava.app.domain.safety.SafetyAlert
import com.cirava.app.domain.safety.SafetyAlertId
import com.cirava.app.domain.safety.SafetyEvent
import com.cirava.app.domain.safety.SafetyPreferences
import com.cirava.app.domain.safety.SafetyPreferencesStore
import com.cirava.app.domain.safety.SafetyRepository
import com.cirava.app.domain.safety.SafetySession
import com.cirava.app.domain.safety.SafetySessionId
import com.cirava.app.domain.safety.SafetyStorageException
import com.cirava.app.domain.safety.SafetyStoreStatus
import com.cirava.app.domain.safety.service.SafetyService
import com.cirava.app.features.safety.SafetyViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId

/**
 * A clock the test can move: the only way to reach a deadline in seconds without a
 * sleep. Starts at the real time so the screens' "until HH:mm" reads naturally.
 */
class MutableClock(private var now: Instant = Instant.now()) : Clock() {
    override fun instant(): Instant = now
    override fun getZone(): ZoneId = ZoneId.systemDefault()
    override fun withZone(zone: ZoneId?): Clock = this
    fun advance(by: Duration) { now = now.plus(by) }
}

/**
 * The safety stack on hardware: the real service and ViewModel over an in-memory
 * store (the Keystore-backed store has its own test), so a run never leaves a
 * session behind on the phone.
 */
object TestSafety {

    class MemoryRepository : SafetyRepository {
        private val sessions = MutableStateFlow<List<SafetySession>>(emptyList())
        private val alerts = MutableStateFlow<List<SafetyAlert>>(emptyList())
        private val mutableStatus = MutableStateFlow<SafetyStoreStatus>(SafetyStoreStatus.Ready)
        override val status: StateFlow<SafetyStoreStatus> = mutableStatus.asStateFlow()
        private val eventFlow = MutableSharedFlow<SafetyEvent>(extraBufferCapacity = 64)
        override val events: Flow<SafetyEvent> = eventFlow.asSharedFlow()

        fun setStatus(status: SafetyStoreStatus) { mutableStatus.value = status }

        override fun observeSessions(): Flow<List<SafetySession>> = sessions.map { it }
        override fun observeAlerts(): Flow<List<SafetyAlert>> = alerts.map { it }
        override suspend fun getSession(id: SafetySessionId): SafetySession? = sessions.value.firstOrNull { it.id == id }
        override suspend fun getSessions(): List<SafetySession> = sessions.value
        override suspend fun getAlert(id: SafetyAlertId): SafetyAlert? = alerts.value.firstOrNull { it.id == id }
        override suspend fun getAlerts(): List<SafetyAlert> = alerts.value
        override suspend fun saveSession(session: SafetySession) {
            if (mutableStatus.value != SafetyStoreStatus.Ready) throw SafetyStorageException()
            sessions.value = sessions.value.filterNot { it.id == session.id } + session
        }
        override suspend fun saveAlert(alert: SafetyAlert) {
            if (mutableStatus.value != SafetyStoreStatus.Ready) throw SafetyStorageException()
            alerts.value = alerts.value.filterNot { it.id == alert.id } + alert
        }
        override suspend fun saveSessionAndAlert(session: SafetySession, alert: SafetyAlert) {
            if (mutableStatus.value != SafetyStoreStatus.Ready) throw SafetyStorageException()
            sessions.value = sessions.value.filterNot { it.id == session.id } + session
            alerts.value = alerts.value.filterNot { it.id == alert.id } + alert
        }
        override suspend fun replaceAlert(old: SafetyAlertId, replacement: SafetyAlert) {
            if (mutableStatus.value != SafetyStoreStatus.Ready) throw SafetyStorageException()
            alerts.value = alerts.value.filterNot { it.id == old || it.id == replacement.id } + replacement
        }
        override suspend fun appendEvent(event: SafetyEvent) { eventFlow.emit(event) }
        override suspend fun reset() {
            sessions.value = emptyList()
            alerts.value = emptyList()
            mutableStatus.value = SafetyStoreStatus.Ready
        }
    }

    class MemoryPreferences(initial: SafetyPreferences = SafetyPreferences.Default) : SafetyPreferencesStore {
        private val state = MutableStateFlow(initial)
        override val preferences: StateFlow<SafetyPreferences> = state.asStateFlow()
        override fun update(transform: (SafetyPreferences) -> SafetyPreferences) { state.value = transform(state.value) }
    }

    class Stack(
        val repository: MemoryRepository,
        val preferences: MemoryPreferences,
        val service: SafetyService,
        val viewModel: SafetyViewModel
    )

    /** The local safety workflow under test offers no arrival places; place watching has its own tests. */
    private object NoPlaces : com.cirava.app.domain.place.PlaceRepository {
        override val status: StateFlow<com.cirava.app.domain.place.PlaceStoreStatus> =
            MutableStateFlow<com.cirava.app.domain.place.PlaceStoreStatus>(com.cirava.app.domain.place.PlaceStoreStatus.Ready)
        override fun observePlacesFor(owner: com.cirava.app.domain.identity.AccountId): Flow<List<com.cirava.app.domain.place.Place>> =
            kotlinx.coroutines.flow.flowOf(emptyList())
        override suspend fun getPlace(id: com.cirava.app.domain.place.PlaceId): com.cirava.app.domain.place.Place? = null
        override suspend fun savePlace(place: com.cirava.app.domain.place.Place) = Unit
        override suspend fun deletePlace(id: com.cirava.app.domain.place.PlaceId) = Unit
        override suspend fun reset() = Unit
    }

    fun stack(
        identity: IdentityRepository,
        clock: Clock,
        circles: TestCircles.Stack,
        foreground: AppForegroundState,
        repository: MemoryRepository = MemoryRepository(),
        preferences: MemoryPreferences = MemoryPreferences()
    ): Stack {
        val service = SafetyService(
            repository = repository,
            circles = circles.repository,
            authorization = CircleAuthorization(circles.repository, clock),
            foreground = foreground,
            // No server in a device test of the local workflow: every audience delivery then honestly
            // reads AwaitingRemoteCapability, which is what the surfaces under test are about.
            gateway = java.util.Optional.empty(),
            clock = clock,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        )
        service.start()
        val viewModel = SafetyViewModel(identity, repository, circles.repository, service, preferences, clock, NoPlaces)
        return Stack(repository, preferences, service, viewModel)
    }
}
