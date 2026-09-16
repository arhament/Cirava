package com.cirava.app.data.location

import com.cirava.app.domain.location.CollectionMode
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.location.EnginePhase
import com.cirava.app.domain.location.LocationAccuracyMode
import com.cirava.app.domain.location.LocationDataSource
import com.cirava.app.domain.location.LocationEvent
import com.cirava.app.domain.location.LocationPermissionStatus
import com.cirava.app.domain.location.LocationSample
import com.cirava.app.domain.location.LocationSource
import com.cirava.app.domain.location.LocationSystemStatus
import com.cirava.app.domain.location.SamplingPlan
import com.cirava.app.domain.location.SamplingPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * The engine over a deterministic data source. What matters here is the contract
 * between "what the app wants" and "what is registered": nothing registered without
 * permission or services, exactly one registration while allowed, none after stop,
 * and every platform event reflected in the phase.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DeviceLocationRepositoryTest {

    private val t0 = Instant.parse("2026-09-16T10:00:00Z")

    private class FakeSource : LocationDataSource {
        var status = LocationSystemStatus(LocationPermissionStatus.Precise, servicesEnabled = true, backgroundRestricted = false, powerSaveMode = false)
        var cached: LocationSample? = null
        val events = MutableSharedFlow<LocationEvent>(extraBufferCapacity = 16)
        var registrations = 0
        var active = 0
        var lastPlan: SamplingPlan? = null

        override fun systemStatus() = status
        override suspend fun lastKnown() = cached
        override fun updates(plan: SamplingPlan): Flow<LocationEvent> = callbackFlow {
            registrations += 1
            active += 1
            lastPlan = plan
            val job = launch { events.collect { trySend(it) } }
            awaitClose { job.cancel(); active -= 1 }
        }
    }

    /**
     * The engine scope lives on the test scheduler as *foreground* work, so
     * `advanceUntilIdle` runs it (background-scope tasks are skipped once the foreground
     * is idle), and is cancelled after each test so no listener outlives it.
     */
    private fun engine(
        configure: FakeSource.() -> Unit = {},
        block: suspend TestScope.(FakeSource, DeviceLocationRepository) -> Unit
    ) = runTest {
        val source = FakeSource().apply(configure)
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + Job())
        val repo = DeviceLocationRepository(source, SamplingPolicy.InitialDefaults, scope)
        try {
            block(source, repo)
        } finally {
            scope.cancel()
            advanceUntilIdle()
        }
    }

    private fun sample(ageSeconds: Long = 0) = LocationSample(
        Coordinate(24.8607, 67.0011), t0.minusSeconds(ageSeconds), t0.minusSeconds(ageSeconds),
        10f, null, null, null, LocationSource.Unknown, LocationAccuracyMode.Precise
    )

    @Test
    fun `idle registers nothing and the initial state reads the system`() = engine() { source, repo ->
        advanceUntilIdle()
        assertEquals(0, source.registrations)
        assertEquals(CollectionMode.Idle, repo.state.value.mode)
        assertEquals(EnginePhase.Idle, repo.state.value.phase)
        assertEquals(source.status, repo.state.value.system)
    }

    @Test
    fun `foreground use registers once and a sample moves the phase to Running`() = engine() { source, repo ->
        repo.setMode(CollectionMode.ForegroundUse)
        advanceUntilIdle()
        assertEquals(1, source.registrations)
        assertEquals(EnginePhase.Acquiring, repo.state.value.phase)
        assertEquals(SamplingPolicy.InitialDefaults.foregroundPrecise, source.lastPlan)

        source.events.emit(LocationEvent.Sample(sample()))
        advanceUntilIdle()
        assertEquals(EnginePhase.Running, repo.state.value.phase)
        assertFalse(repo.state.value.latestIsLastKnown)
        assertEquals(1, repo.state.value.telemetry.sampleCount)
    }

    @Test
    fun `setting the same mode twice does not register twice`() = engine() { source, repo ->
        repo.setMode(CollectionMode.ForegroundUse)
        repo.setMode(CollectionMode.ForegroundUse)
        advanceUntilIdle()
        assertEquals(1, source.registrations)
        assertEquals(1, source.active)
    }

    @Test
    fun `stopping releases the listener and returns to Idle, keeping the last sample`() = engine() { source, repo ->
        repo.setMode(CollectionMode.ForegroundUse)
        advanceUntilIdle()
        source.events.emit(LocationEvent.Sample(sample()))
        advanceUntilIdle()
        repo.setMode(CollectionMode.Idle)
        advanceUntilIdle()
        assertEquals(0, source.active)
        assertEquals(EnginePhase.Idle, repo.state.value.phase)
        assertTrue(repo.state.value.latest != null)
    }

    @Test
    fun `no permission means nothing is registered, and granting it later starts collection`() = engine({ status = status.copy(permission = LocationPermissionStatus.NotGranted) }) { source, repo ->
        repo.setMode(CollectionMode.ForegroundUse)
        advanceUntilIdle()
        assertEquals(0, source.registrations)
        assertEquals(CollectionMode.ForegroundUse, repo.state.value.mode)

        source.status = source.status.copy(permission = LocationPermissionStatus.Approximate)
        repo.refreshSystemStatus()
        advanceUntilIdle()
        assertEquals(1, source.registrations)
        assertEquals(SamplingPolicy.InitialDefaults.foregroundApproximate, source.lastPlan)
    }

    @Test
    fun `services turned off mid-run releases the listener`() = engine() { source, repo ->
        repo.setMode(CollectionMode.ForegroundUse)
        advanceUntilIdle()
        source.status = source.status.copy(servicesEnabled = false)
        repo.refreshSystemStatus()
        advanceUntilIdle()
        assertEquals(0, source.active)
        assertEquals(EnginePhase.Idle, repo.state.value.phase)
        assertFalse(repo.state.value.system.servicesEnabled)
    }

    @Test
    fun `permission lost during collection drops the mode so the screen must ask again`() = engine() { source, repo ->
        repo.setMode(CollectionMode.ForegroundUse)
        advanceUntilIdle()
        source.status = source.status.copy(permission = LocationPermissionStatus.NotGranted)
        source.events.emit(LocationEvent.PermissionLost)
        advanceUntilIdle()
        assertEquals(CollectionMode.Idle, repo.state.value.mode)
        assertEquals(EnginePhase.Idle, repo.state.value.phase)
        assertEquals(LocationPermissionStatus.NotGranted, repo.state.value.system.permission)
        assertEquals(0, source.active)
    }

    @Test
    fun `provider disabled and restored are reflected without re-registering`() = engine() { source, repo ->
        repo.setMode(CollectionMode.ForegroundUse)
        advanceUntilIdle()
        source.events.emit(LocationEvent.ProviderUnavailable)
        advanceUntilIdle()
        assertEquals(EnginePhase.ProviderUnavailable, repo.state.value.phase)
        source.events.emit(LocationEvent.ProviderRestored)
        advanceUntilIdle()
        assertEquals(EnginePhase.Acquiring, repo.state.value.phase)
        assertEquals(1, source.registrations)
    }

    @Test
    fun `a failure is named and the listener released`() = engine() { source, repo ->
        repo.setMode(CollectionMode.ForegroundUse)
        advanceUntilIdle()
        source.events.emit(LocationEvent.Failure("IllegalArgumentException"))
        advanceUntilIdle()
        assertEquals(EnginePhase.Failed("IllegalArgumentException"), repo.state.value.phase)
        assertEquals(0, source.active)
    }

    @Test
    fun `a cached position is surfaced as last-known and replaced by the first live fix`() = engine({ cached = sample(ageSeconds = 900) }) { source, repo ->
        repo.setMode(CollectionMode.ForegroundUse)
        advanceUntilIdle()
        assertTrue(repo.state.value.latestIsLastKnown)
        assertEquals(EnginePhase.Acquiring, repo.state.value.phase)

        source.events.emit(LocationEvent.Sample(sample()))
        advanceUntilIdle()
        assertFalse(repo.state.value.latestIsLastKnown)
        assertEquals(EnginePhase.Running, repo.state.value.phase)
    }

    @Test
    fun `no cached position means no last-known`() = engine() { source, repo ->
        repo.setMode(CollectionMode.ForegroundUse)
        advanceUntilIdle()
        assertNull(repo.state.value.latest)
    }

    @Test
    fun `power save mode stretches the plan that is actually requested`() = engine({ status = status.copy(powerSaveMode = true) }) { source, repo ->
        repo.setMode(CollectionMode.ForegroundUse)
        advanceUntilIdle()
        assertEquals(
            SamplingPolicy.InitialDefaults.foregroundPrecise.interval * SamplingPolicy.InitialDefaults.powerSaveStretch,
            source.lastPlan!!.interval
        )
    }
}
