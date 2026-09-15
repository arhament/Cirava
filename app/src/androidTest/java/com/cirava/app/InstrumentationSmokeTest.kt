package com.cirava.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Proves the instrumentation path itself works against this app on this device.
 *
 * Deliberately has NO rules — in particular no Compose rule, which would launch a host
 * activity. When a Compose UI test hangs or fails, run this first: if it passes, the
 * instrumentation runner, APK signing, and package targeting are fine and the problem
 * is in activity launch or Compose synchronisation (on MIUI, usually a blocked
 * background activity start — see TESTING.md). If this fails, nothing above it can be
 * trusted.
 */
@RunWith(AndroidJUnit4::class)
class InstrumentationSmokeTest {

    @Test
    fun instrumentationCanCompleteATest() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals("com.cirava.app", context.packageName)
    }
}
