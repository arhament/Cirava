package com.cirava.app.domain.location

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Pins the *shape* of the sampling policy — Idle asks for nothing, approximate never
 * asks for more than precise, power saver only ever stretches — not the specific
 * numbers, which are initial defaults pending telemetry.
 */
class SamplingPolicyTest {

    private val policy = SamplingPolicy.InitialDefaults

    @Test
    fun `Idle produces no plan at all`() {
        LocationAccuracyMode.entries.forEach { mode ->
            assertNull(policy.plan(CollectionMode.Idle, mode, powerSaveMode = false))
            assertNull(policy.plan(CollectionMode.Idle, mode, powerSaveMode = true))
        }
    }

    @Test
    fun `foreground precise never asks for high accuracy by default`() {
        val plan = policy.plan(CollectionMode.ForegroundUse, LocationAccuracyMode.Precise, false)!!
        assertTrue(plan.quality != SamplingQuality.HighAccuracy)
    }

    @Test
    fun `approximate asks for less than precise`() {
        val precise = policy.plan(CollectionMode.ForegroundUse, LocationAccuracyMode.Precise, false)!!
        val approx = policy.plan(CollectionMode.ForegroundUse, LocationAccuracyMode.Approximate, false)!!
        assertTrue(approx.interval >= precise.interval)
        assertEquals(SamplingQuality.LowPower, approx.quality)
    }

    @Test
    fun `unknown accuracy mode is treated as approximate`() {
        assertEquals(
            policy.plan(CollectionMode.ForegroundUse, LocationAccuracyMode.Approximate, false),
            policy.plan(CollectionMode.ForegroundUse, LocationAccuracyMode.Unknown, false)
        )
    }

    @Test
    fun `power saver stretches intervals and changes nothing else`() {
        val normal = policy.plan(CollectionMode.ForegroundUse, LocationAccuracyMode.Precise, false)!!
        val saver = policy.plan(CollectionMode.ForegroundUse, LocationAccuracyMode.Precise, true)!!
        assertEquals(normal.interval * policy.powerSaveStretch, saver.interval)
        assertEquals(normal.minInterval * policy.powerSaveStretch, saver.minInterval)
        assertEquals(normal.quality, saver.quality)
        assertEquals(normal.maxDelay, saver.maxDelay)
    }

    @Test
    fun `a plan cannot have a min interval above its interval or a negative delay`() {
        assertThrows(IllegalArgumentException::class.java) {
            SamplingPlan(SamplingQuality.LowPower, 5.seconds, 6.seconds, Duration.ZERO)
        }
        assertThrows(IllegalArgumentException::class.java) {
            SamplingPlan(SamplingQuality.LowPower, 0.seconds, 0.seconds, Duration.ZERO)
        }
        assertThrows(IllegalArgumentException::class.java) {
            SamplingPlan(SamplingQuality.LowPower, 5.seconds, 1.seconds, (-1).seconds)
        }
    }

    @Test
    fun `the policy is a parameter, so re-deriving it is configuration`() {
        val tuned = SamplingPolicy(foregroundPrecise = SamplingPlan(SamplingQuality.HighAccuracy, 1.seconds, 1.seconds, Duration.ZERO))
        assertEquals(1.seconds, tuned.plan(CollectionMode.ForegroundUse, LocationAccuracyMode.Precise, false)!!.interval)
        assertThrows(IllegalArgumentException::class.java) { SamplingPolicy(powerSaveStretch = 0) }
    }
}
