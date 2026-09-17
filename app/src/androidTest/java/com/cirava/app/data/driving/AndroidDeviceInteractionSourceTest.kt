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

    /** Runs the command to completion: the stream ends when the command has. */
    private fun shell(command: String) {
        val fd = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        android.os.ParcelFileDescriptor.AutoCloseInputStream(fd).use { it.readBytes() }
    }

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
        // A secure keyguard cannot be dismissed by automation (`wm dismiss-keyguard` only clears an
        // insecure one); on such a phone the sleep/wake cycle would leave the keyguard up and every
        // later activity test refused unless a person unlocks it — a gate must not depend on that.
        // The registration test above still runs everywhere; this cycle runs on phones without a lock.
        val keyguard = context.getSystemService(android.app.KeyguardManager::class.java)
        org.junit.Assume.assumeFalse("secure keyguard: the sleep/wake cycle needs a person to unlock the phone", keyguard.isDeviceSecure)
        val received = mutableListOf<InteractionKind>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope.launch { source.interactions().collect { received += it } }
        withTimeout(5_000) { source.registrations.first { it == 1 } }
        // Two shell commands issued back to back race each other (a wake seen before the sleep
        // leaves the phone asleep): wait for the phone to be off before asking it to wake.
        val power = context.getSystemService(android.os.PowerManager::class.java)
        shell("input keyevent KEYCODE_SLEEP")
        withTimeout(5_000) { while (power.isInteractive) kotlinx.coroutines.delay(50) }
        println("CIRAVA-DRIVING screen-test asleep")
        shell("input keyevent KEYCODE_WAKEUP")
        // The broadcast arrives on the main thread; wait for it, bounded.
        withTimeout(10_000) { while (received.isEmpty()) kotlinx.coroutines.delay(100) }
        println("CIRAVA-DRIVING screen-test screen-on received")
        // Leave the phone as found: a dismiss issued while the keyguard is still animating in is
        // dropped on MIUI, so ask until it is actually gone, bounded, or every later activity test
        // is refused with "KeyguardLocked".
        val unlocked = kotlinx.coroutines.withTimeoutOrNull(15_000) {
            while (keyguard.isKeyguardLocked) { shell("wm dismiss-keyguard"); kotlinx.coroutines.delay(250) }
            true
        }
        assertEquals("the keyguard did not clear after the wake; later activity tests would be refused", true, unlocked)
        scope.cancel()
        withTimeout(5_000) { source.registrations.first { it == 0 } }
        assertEquals(listOf(InteractionKind.ScreenOn), received.distinct())
        println("CIRAVA-DRIVING screen-on observed=${received.size}")
    }
}
