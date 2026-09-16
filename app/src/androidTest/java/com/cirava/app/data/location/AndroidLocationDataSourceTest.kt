package com.cirava.app.data.location

import android.Manifest
import android.content.pm.PackageManager
import android.location.LocationManager
import androidx.core.content.ContextCompat
import androidx.test.platform.app.InstrumentationRegistry
import com.cirava.app.domain.location.CollectionMode
import com.cirava.app.domain.location.LocationAccuracyMode
import com.cirava.app.domain.location.LocationEvent
import com.cirava.app.domain.location.LocationPermissionStatus
import com.cirava.app.domain.location.SamplingPolicy
import com.cirava.app.domain.location.TimestampPolicy
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant

/**
 * The platform boundary against the real Android location stack. These tests do not
 * grant themselves anything: they read the device's actual permission and settings
 * state and assert that the data source reports it truthfully, then behave
 * accordingly. The same class therefore runs meaningfully under precise, approximate,
 * denied and services-off configurations set from `adb` (TESTING.md). Each test prints
 * a `CIRAVA-LOCATION` line so the runner log shows which branch actually ran.
 */
class AndroidLocationDataSourceTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val source = AndroidLocationDataSource(context, Clock.systemUTC(), TimestampPolicy.InitialDefaults)

    private fun granted(p: String) = ContextCompat.checkSelfPermission(context, p) == PackageManager.PERMISSION_GRANTED

    private val realPermission: LocationPermissionStatus
        get() = when {
            granted(Manifest.permission.ACCESS_FINE_LOCATION) -> LocationPermissionStatus.Precise
            granted(Manifest.permission.ACCESS_COARSE_LOCATION) -> LocationPermissionStatus.Approximate
            else -> LocationPermissionStatus.NotGranted
        }

    private val realServices: Boolean
        get() = context.getSystemService(LocationManager::class.java).isLocationEnabled

    @Test
    fun systemStatus_reportsTheRealGrantAndSwitch() {
        val status = source.systemStatus()
        assertEquals(realPermission, status.permission)
        assertEquals(realServices, status.servicesEnabled)
        println("CIRAVA-LOCATION status=$status")
    }

    @Test
    fun lastKnown_isNullWithoutPermission_orAValidSampleWithIt(): Unit = runBlocking {
        val last = source.lastKnown()
        if (realPermission == LocationPermissionStatus.NotGranted) {
            assertNull(last)
            println("CIRAVA-LOCATION lastKnown=null (no permission)")
        } else if (last != null) {
            assertEquals(realPermission.accuracyMode, last.accuracyMode)
            assertFalse(last.capturedAt.isAfter(last.receivedAt))
            assertFalse(last.capturedAt.isAfter(Instant.now().plusSeconds(5)))
            println("CIRAVA-LOCATION lastKnown age=${last.age(Instant.now())} accuracy=${last.accuracyMeters} source=${last.source} mocked=${last.mocked}")
        } else {
            println("CIRAVA-LOCATION lastKnown=none")
        }
        assertEquals(0, source.activeListeners.get())
    }

    @Test
    fun updates_withoutPermission_reportsPermissionLost_andRegistersNothing(): Unit = runBlocking {
        if (realPermission != LocationPermissionStatus.NotGranted) {
            println("CIRAVA-LOCATION branch=not-run (permission granted; denial path needs a denied run)")
            return@runBlocking
        }
        val plan = SamplingPolicy.InitialDefaults.plan(CollectionMode.ForegroundUse, LocationAccuracyMode.Unknown, false)!!
        val first = source.updates(plan).first()
        assertEquals(LocationEvent.PermissionLost, first)
        assertEquals(0, source.activeListeners.get())
        println("CIRAVA-LOCATION branch=denied event=$first")
    }

    @Test
    fun updates_withPermission_registersReleasesAndDeliversHonestSamples(): Unit = runBlocking {
        if (realPermission == LocationPermissionStatus.NotGranted || !realServices) {
            println("CIRAVA-LOCATION branch=not-run (permission=$realPermission services=$realServices)")
            return@runBlocking
        }
        val plan = SamplingPolicy.InitialDefaults.plan(CollectionMode.ForegroundUse, realPermission.accuracyMode, false)!!

        // Approximate-only apps are throttled by the platform to a cadence far beyond a
        // test's patience; only a precise run waits for a fix. Both runs verify release.
        val waitMillis = if (realPermission == LocationPermissionStatus.Precise) 90_000L else 3_000L
        val event = withTimeoutOrNull(waitMillis) {
            source.updates(plan)
                .onEach { assertTrue("$it", it is LocationEvent.Sample || it is LocationEvent.ProviderUnavailable || it is LocationEvent.ProviderRestored) }
                .first { it is LocationEvent.Sample }
        }
        // Whatever happened, the listener must be gone once collection ended.
        assertEquals(0, source.activeListeners.get())

        // Whether a fix arrives inside the window is the platform's decision, not the
        // engine's: this process has no visible activity, so Android's background location
        // limits apply (observed on the Xiaomi: none in 90 s here, a fix within seconds in
        // LocationScreenStateTest, which runs with a foreground activity). Honesty of a
        // delivered sample is asserted here; delivery is proven by the screen test.
        val sample = (event as? LocationEvent.Sample)?.sample
        if (sample != null) {
            assertEquals(realPermission.accuracyMode, sample.accuracyMode)
            assertFalse(sample.capturedAt.isAfter(sample.receivedAt))
            assertTrue(sample.accuracyMeters == null || sample.accuracyMeters > 0f)
            println(
                "CIRAVA-LOCATION branch=$realPermission sample age=${sample.age(Instant.now())} latency=${sample.transitLatency} " +
                    "accuracy=${sample.accuracyMeters} source=${sample.source} mocked=${sample.mocked} skew=${sample.clockSkewSuspected}"
            )
        } else {
            println("CIRAVA-LOCATION branch=$realPermission sample=none within ${waitMillis}ms")
        }
    }

    @Test
    fun cancellingBeforeAnyFix_leavesNoListener(): Unit = runBlocking {
        if (realPermission == LocationPermissionStatus.NotGranted) {
            println("CIRAVA-LOCATION branch=not-run (no permission)")
            return@runBlocking
        }
        val plan = SamplingPolicy.InitialDefaults.plan(CollectionMode.ForegroundUse, realPermission.accuracyMode, false)!!
        withTimeoutOrNull(500) { source.updates(plan).collect { } }
        assertEquals(0, source.activeListeners.get())
        println("CIRAVA-LOCATION branch=cancel listeners=${source.activeListeners.get()}")
    }
}
