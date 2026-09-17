package com.cirava.app.testing

import android.content.Context
import com.cirava.app.data.driving.AndroidDeviceInteractionSource
import com.cirava.app.domain.driving.DeviceInteractionSource
import com.cirava.app.domain.driving.DrivingAbandonPolicy
import com.cirava.app.domain.driving.DrivingEvent
import com.cirava.app.domain.driving.DrivingEvidencePolicy
import com.cirava.app.domain.driving.DrivingRecord
import com.cirava.app.domain.driving.DrivingRepository
import com.cirava.app.domain.driving.DrivingStorageException
import com.cirava.app.domain.driving.DrivingStoreStatus
import com.cirava.app.domain.driving.MovementPolicy
import com.cirava.app.domain.driving.service.DrivingService
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.location.CollectionMode
import com.cirava.app.domain.location.EnginePhase
import com.cirava.app.domain.location.FreshnessPolicy
import com.cirava.app.domain.location.LocationPermissionStatus
import com.cirava.app.domain.location.LocationRepository
import com.cirava.app.domain.location.LocationSample
import com.cirava.app.domain.location.LocationSystemStatus
import com.cirava.app.domain.location.LocationTelemetry
import com.cirava.app.domain.location.OwnLocationState
import com.cirava.app.domain.notification.AppForegroundState
import com.cirava.app.domain.safety.service.SafetyService
import com.cirava.app.features.driving.DrivingViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.Clock

/**
 * The driving stack on hardware: the real service and ViewModel over an in-memory
 * store and the *real* Android interaction source (so the receiver lifecycle is what
 * is tested). Evidence comes from whatever [LocationRepository] the test passes: the real
 * engine, or [FakeLocation] when a test needs a speed it can control.
 */
object TestDriving {

    /** A location engine the test drives by hand: the only way to put a speed in front of the policy on demand. */
    class FakeLocation : LocationRepository {
        private val flow = MutableStateFlow(
            OwnLocationState(CollectionMode.Idle, LocationSystemStatus(LocationPermissionStatus.Precise, true, false, false), EnginePhase.Idle, null, false, LocationTelemetry.Snapshot.Empty)
        )
        override val state: StateFlow<OwnLocationState> = flow
        override fun setMode(mode: CollectionMode) { flow.value = flow.value.copy(mode = mode) }
        override fun refreshSystemStatus() {}
        fun fix(sample: LocationSample) { flow.value = flow.value.copy(phase = EnginePhase.Running, latest = sample, latestIsLastKnown = false) }
    }

    class MemoryRepository : DrivingRepository {
        private val stored = MutableStateFlow(DrivingRecord.Empty)
        private val mutableStatus = MutableStateFlow<DrivingStoreStatus>(DrivingStoreStatus.Ready)
        override val status: StateFlow<DrivingStoreStatus> = mutableStatus.asStateFlow()
        override val record: Flow<DrivingRecord> = stored.asStateFlow()
        private val eventFlow = MutableSharedFlow<DrivingEvent>(extraBufferCapacity = 64)
        override val events: Flow<DrivingEvent> = eventFlow.asSharedFlow()

        fun setStatus(status: DrivingStoreStatus) { mutableStatus.value = status }
        override suspend fun get(): DrivingRecord = stored.value
        override suspend fun update(transform: (DrivingRecord) -> DrivingRecord) {
            if (mutableStatus.value != DrivingStoreStatus.Ready) throw DrivingStorageException()
            stored.value = transform(stored.value)
        }
        override suspend fun appendEvent(event: DrivingEvent) { eventFlow.emit(event) }
        override suspend fun reset() { stored.value = DrivingRecord.Empty; mutableStatus.value = DrivingStoreStatus.Ready }
    }

    class Stack(
        val repository: MemoryRepository,
        val interactions: AndroidDeviceInteractionSource,
        val service: DrivingService,
        val viewModel: DrivingViewModel
    )

    fun stack(
        context: Context,
        identity: IdentityRepository,
        clock: Clock,
        circles: TestCircles.Stack,
        location: LocationRepository,
        safety: SafetyService,
        foreground: AppForegroundState,
        repository: MemoryRepository = MemoryRepository(),
        interactions: AndroidDeviceInteractionSource = AndroidDeviceInteractionSource(context.applicationContext)
    ): Stack {
        val service = DrivingService(
            repository = repository,
            circles = circles.repository,
            location = location,
            interactions = interactions as DeviceInteractionSource,
            foreground = foreground,
            freshness = FreshnessPolicy.InitialDefaults,
            movement = MovementPolicy.InitialDefaults,
            evidencePolicy = DrivingEvidencePolicy.InitialDefaults,
            abandonPolicy = DrivingAbandonPolicy.InitialDefaults,
            clock = clock,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        )
        service.start()
        val viewModel = DrivingViewModel(identity, repository, service, circles.repository, safety, clock)
        return Stack(repository, interactions, service, viewModel)
    }
}
