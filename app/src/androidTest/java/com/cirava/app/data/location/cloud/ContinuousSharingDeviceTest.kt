package com.cirava.app.data.location.cloud

import android.app.NotificationManager
import android.content.Intent
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.cirava.app.MainActivity
import com.cirava.app.data.location.AndroidLocationDataSource
import com.cirava.app.data.location.DeviceLocationRepository
import com.cirava.app.data.location.FusedLocationDataSource
import com.cirava.app.data.location.LocationProviderSelector
import com.cirava.app.domain.location.CollectionMode
import com.cirava.app.domain.location.EnginePhase
import com.cirava.app.domain.location.LocationPermissionStatus
import com.cirava.app.domain.location.SamplingPolicy
import com.cirava.app.domain.location.TimestampPolicy
import com.cirava.app.domain.location.cloud.LocationPowerPolicy
import com.cirava.app.domain.notification.AppForegroundState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.time.Clock

/**
 * The continuous-sharing model on the phone (docs/adr/0040): the service starts only
 * from a visible app, shows its notification at once, keeps the engine collecting with
 * the app in the background, and Stop — the notification's action — ends it. What it
 * cannot prove is a day's battery; the benchmark document owns that measurement.
 */
class ContinuousSharingDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val notifications = context.getSystemService(NotificationManager::class.java)

    private fun shown(): Boolean = notifications.activeNotifications.any { it.id == ContinuousSharingService.NOTIFICATION_ID }

    private suspend fun until(millis: Long, condition: () -> Boolean): Boolean = withTimeoutOrNull(millis) { while (!condition()) kotlinx.coroutines.delay(200); true } ?: false

    @Test
    fun theServiceStartsOnlyFromAVisibleAppKeepsCollectingInTheBackgroundAndStopsOnStop(): Unit = runBlocking {
        val foreground = AppForegroundState()
        val controller = ContinuousSharingController(AndroidForegroundServiceLauncher(context), foreground)
        val clock = Clock.systemUTC()
        val selector = LocationProviderSelector(context, FusedLocationDataSource(context, clock, TimestampPolicy.InitialDefaults), AndroidLocationDataSource(context, clock, TimestampPolicy.InitialDefaults))
        assumeTrue("precise or approximate permission is needed", selector.systemStatus().permission != LocationPermissionStatus.NotGranted)
        val engine = DeviceLocationRepository(selector, SamplingPolicy.InitialDefaults, CoroutineScope(SupervisorJob() + Dispatchers.Default))

        // Not visible: the controller refuses before Android would.
        foreground.set(false)
        assertFalse(controller.start())
        assertFalse(controller.running.value)

        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            foreground.set(true)
            assertTrue(controller.start())
            assertTrue("the notification is up within seconds of the tap", until(5_000) { shown() })

            // Collection under the continuous plan, then the app goes to the background: fixes keep coming.
            engine.setContinuousPlan(LocationPowerPolicy.InitialDefaults.stationary.copy(interval = kotlin.time.Duration.parse("5s"), minInterval = kotlin.time.Duration.parse("2s"), minDisplacementMeters = 0f))
            engine.requestMode("test", CollectionMode.ContinuousSharing)
            scenario.moveToState(Lifecycle.State.CREATED)
            foreground.set(false)
            val fix = withTimeoutOrNull(90_000) { engine.state.first { it.phase == EnginePhase.Running && it.latest != null && !it.latestIsLastKnown } }
            assertTrue("a fix arrives with the app in the background while the service runs (indoors this can take a minute)", fix != null)
            assertTrue(shown())

            // Stop from the notification's action: the service ends and the notification goes.
            context.startService(Intent(context, ContinuousSharingService::class.java).setAction(ContinuousSharingService.ACTION_STOP))
            assertTrue("the notification is gone after Stop", until(5_000) { !shown() })
            // The service told the app's own controller; this test's controller learns it by asking for a stop, which is idempotent.
            controller.stop()
            assertFalse(controller.running.value)
        } finally {
            engine.requestMode("test", CollectionMode.Idle)
            controller.stop()
            scenario.close()
        }
        assertEquals(CollectionMode.Idle, engine.state.value.mode)
    }
}
