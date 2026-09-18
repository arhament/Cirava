package com.cirava.app.domain.location

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Boundary behaviour of freshness classification.
 *
 * These assertions pin the *policy shape* — inclusive upper bounds, ordered tiers, no
 * gaps — rather than blessing the specific default durations, which are explicitly
 * provisional pending Phase 3 telemetry. Re-tuning the thresholds should not break
 * these tests; changing the classification contract should.
 */
class FreshnessPolicyTest {

    private val policy = FreshnessPolicy.InitialDefaults

    @Test
    fun `age at or below liveWithin is Live`() {
        assertEquals(LocationFreshness.Live, policy.classify(0.seconds))
        assertEquals(LocationFreshness.Live, policy.classify(policy.liveWithin))
    }

    @Test
    fun `age just past liveWithin is Recent`() {
        assertEquals(
            LocationFreshness.Recent,
            policy.classify(policy.liveWithin + 1.milliseconds)
        )
        assertEquals(LocationFreshness.Recent, policy.classify(policy.recentWithin))
    }

    @Test
    fun `age just past recentWithin is Aging`() {
        assertEquals(
            LocationFreshness.Aging,
            policy.classify(policy.recentWithin + 1.milliseconds)
        )
        assertEquals(LocationFreshness.Aging, policy.classify(policy.agingWithin))
    }

    @Test
    fun `age past agingWithin is Stale`() {
        assertEquals(
            LocationFreshness.Stale,
            policy.classify(policy.agingWithin + 1.milliseconds)
        )
        assertEquals(LocationFreshness.Stale, policy.classify(6.hours))
    }

    @Test
    fun `every tier is reachable so no age is unclassifiable`() {
        val classified = listOf(
            policy.classify(1.seconds),
            policy.classify(2.minutes),
            policy.classify(20.minutes),
            policy.classify(90.minutes)
        )
        assertEquals(
            listOf(
                LocationFreshness.Live,
                LocationFreshness.Recent,
                LocationFreshness.Aging,
                LocationFreshness.Stale
            ),
            classified
        )
    }

    @Test
    fun `a custom policy reclassifies the same age`() {
        // Proves thresholds are genuinely a parameter, so Phase 3 can re-derive them
        // from measurement without touching call sites.
        val aggressive = FreshnessPolicy(
            liveWithin = 5.seconds,
            recentWithin = 30.seconds,
            agingWithin = 2.minutes
        )
        assertEquals(LocationFreshness.Live, policy.classify(20.seconds))
        assertEquals(LocationFreshness.Recent, aggressive.classify(20.seconds))
    }

    @Test
    fun `out-of-order thresholds are rejected at construction`() {
        assertThrows(IllegalArgumentException::class.java) {
            FreshnessPolicy(
                liveWithin = 10.minutes,
                recentWithin = 1.minutes,
                agingWithin = 30.minutes
            )
        }
    }
}
