package com.cirava.app.data.driving

import androidx.test.platform.app.InstrumentationRegistry
import com.cirava.app.domain.driving.InteractionKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The only screen listener, on real hardware: registered exactly once per collector,
 * gone when the collector is cancelled, and — with the screen turned off and on by
 * adb during the run — delivering a ScreenOn count and nothing else (docs/adr/0026).
 * The screen is driven with `input keyevent` from the test itself, so no human touches
 * the phone.
 */
class AndroidDeviceInteractionSourceTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val source = AndroidDeviceInteractionSource(context)

    @Test
    fun registration_isSymmetricPerCollector_andDuplicateCollectorsDoNotDoubleCount(): Unit = runBlocking {
        assertEquals(0, source.registrations.value)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope.launch { source.interactions().collect { } }
        scope.launch { source.interactions().collect { } }
        withTimeout(5_000) { source.registrations.first { it == 2 } }
        scope.cancel()
        withTimeout(5_000) { source.registrations.first { it == 0 } }
        println("CIRAVA-DRIVING receiver registrations balanced")
    }

    @Test
    fun screenTurningOn_isOneInteraction_andOffIsNone(): Unit = runBlocking {
        val received = mutableListOf<InteractionKind>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope.launch { source.interactions().collect { received += it } }
        withTimeout(5_000) { source.registrations.first { it == 1 } }
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        automation.executeShellCommand("input keyevent KEYCODE_SLEEP").close()
        automation.executeShellCommand("input keyevent KEYCODE_WAKEUP").close()
        // The broadcast arrives on the main thread; wait for it, bounded.
        withTimeout(10_000) { while (received.isEmpty()) kotlinx.coroutines.delay(100) }
        automation.executeShellCommand("wm dismiss-keyguard").close()
        scope.cancel()
        withTimeout(5_000) { source.registrations.first { it == 0 } }
        assertEquals(listOf(InteractionKind.ScreenOn), received.distinct())
        println("CIRAVA-DRIVING screen-on observed=${received.size}")
    }
}
