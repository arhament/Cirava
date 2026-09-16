package com.cirava.app.data.location

import com.cirava.app.domain.location.CollectionMode
import com.cirava.app.domain.location.EnginePhase
import com.cirava.app.domain.location.LocationDataSource
import com.cirava.app.domain.location.LocationEvent
import com.cirava.app.domain.location.LocationPermissionStatus
import com.cirava.app.domain.location.LocationRepository
import com.cirava.app.domain.location.LocationTelemetry
import com.cirava.app.domain.location.OwnLocationState
import com.cirava.app.domain.location.SamplingPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The one location engine in the process. Holds the desired [CollectionMode] and
 * keeps a platform listener registered exactly when that mode *and* the system
 * status allow it — nothing is registered without permission, and a lost permission
 * or a disabled provider is reflected in the state rather than swallowed.
 *
 * "Mode" is what the app wants; the coroutine [job] is what is actually running.
 * [reconcile] is the only place the two are compared, and it runs after every mode
 * change and every status refresh, so a permission granted mid-screen starts
 * collection without the screen needing to know how.
 *
 * Holds no history: the state carries the latest sample only, and the telemetry
 * carries numbers, never positions. Nothing survives process death.
 */
@Singleton
class DeviceLocationRepository @Inject constructor(
    private val source: LocationDataSource,
    private val policy: SamplingPolicy,
    private val scope: CoroutineScope
) : LocationRepository {

    private val telemetry = LocationTelemetry()
    private val lock = Any()
    private var job: Job? = null

    private val mutableState = MutableStateFlow(
        OwnLocationState(
            mode = CollectionMode.Idle,
            system = source.systemStatus(),
            phase = EnginePhase.Idle,
            latest = null,
            latestIsLastKnown = false,
            telemetry = LocationTelemetry.Snapshot.Empty
        )
    )
    override val state: StateFlow<OwnLocationState> = mutableState.asStateFlow()

    override fun setMode(mode: CollectionMode) {
        synchronized(lock) {
            if (mutableState.value.mode == mode) return
            mutableState.update { it.copy(mode = mode, system = source.systemStatus()) }
            reconcile()
        }
    }

    override fun refreshSystemStatus() {
        synchronized(lock) {
            mutableState.update { it.copy(system = source.systemStatus()) }
            reconcile()
        }
    }

    /** Must hold [lock]. */
    private fun reconcile() {
        val s = mutableState.value
        val allowed = s.mode == CollectionMode.ForegroundUse &&
            s.system.permission != LocationPermissionStatus.NotGranted &&
            s.system.servicesEnabled
        val running = job != null
        when {
            allowed && !running -> start(s)
            !allowed && running -> stop()
        }
    }

    /** Must hold [lock]. */
    private fun start(s: OwnLocationState) {
        val plan = policy.plan(s.mode, s.system.permission.accuracyMode, s.system.powerSaveMode) ?: return
        telemetry.reset()
        mutableState.update { it.copy(phase = EnginePhase.Acquiring, telemetry = telemetry.snapshot()) }
        val started = scope.launch {
            source.lastKnown()?.let { last ->
                // Only if nothing better arrived first: a live fix always beats a cached one.
                mutableState.update { if (it.latest == null || it.latestIsLastKnown) it.copy(latest = last, latestIsLastKnown = true) else it }
            }
            source.updates(plan).collect { event ->
                when (event) {
                    is LocationEvent.Sample -> {
                        telemetry.record(event.sample)
                        mutableState.update {
                            it.copy(phase = EnginePhase.Running, latest = event.sample, latestIsLastKnown = false, telemetry = telemetry.snapshot())
                        }
                    }
                    LocationEvent.ProviderUnavailable ->
                        mutableState.update { it.copy(phase = EnginePhase.ProviderUnavailable) }
                    LocationEvent.ProviderRestored -> mutableState.update {
                        it.copy(phase = if (it.latest != null && !it.latestIsLastKnown) EnginePhase.Running else EnginePhase.Acquiring)
                    }
                    LocationEvent.PermissionLost -> {
                        // The grant is gone. Drop the mode too: the screen must ask again, not retry.
                        mutableState.update { it.copy(mode = CollectionMode.Idle, phase = EnginePhase.Idle, system = source.systemStatus()) }
                        cancel()
                    }
                    is LocationEvent.Failure -> {
                        mutableState.update { it.copy(phase = EnginePhase.Failed(event.cause)) }
                        cancel()
                    }
                }
            }
        }
        job = started
        started.invokeOnCompletion {
            synchronized(lock) { if (job === started) job = null }
        }
    }

    /** Must hold [lock]. */
    private fun stop() {
        job?.cancel()
        job = null
        mutableState.update { it.copy(phase = EnginePhase.Idle) }
    }
}
