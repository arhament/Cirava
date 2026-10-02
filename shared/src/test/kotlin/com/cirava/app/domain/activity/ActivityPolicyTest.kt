package com.cirava.app.domain.activity

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.driving.DrivingEvidence
import com.cirava.app.domain.driving.EvidenceReason
import com.cirava.app.domain.driving.MovementPolicy
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.LocationAccuracyMode
import com.cirava.app.domain.location.LocationSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant

/**
 * Automatic activity (docs/adr/0046): the bands, the hysteresis that stops it flapping, and the line
 * between "not moving" and "I don't know".
 */
class ActivityPolicyTest {

    private val policy = ActivityPolicy.InitialDefaults
    private val movement = MovementPolicy.InitialDefaults
    private val start = Instant.parse("2026-10-02T09:00:00Z")

    private fun sample(
        speed: Float?,
        at: Instant,
        precise: Boolean = true,
        mocked: Boolean = false
    ) = DrivingEvidence(
        capturedAt = at,
        accuracyMode = if (precise) LocationAccuracyMode.Precise else LocationAccuracyMode.Approximate,
        mocked = mocked,
        source = LocationSource.Gnss,
        speedMps = speed,
        level = speed?.let(movement::classify)
    )

    /** Feeds a run of samples at a fixed cadence, returning the final state and every transition seen. */
    private fun run(
        speeds: List<Float?>,
        everySeconds: Long = 15,
        from: ActivityState = ActivityState.start(start),
        startAt: Instant = start
    ): Pair<ActivityState, List<ActivityTransition>> {
        var state = from
        val transitions = mutableListOf<ActivityTransition>()
        speeds.forEachIndexed { i, speed ->
            val now = startAt.plusSeconds(everySeconds * (i + 1))
            val advance = policy.advance(state, sample(speed, now), now)
            state = advance.state
            advance.transition?.let { transitions += it }
        }
        return state to transitions
    }

    // ---- the bands -------------------------------------------------------------------------------

    @Test
    fun `each band is a speed range, and its boundaries are exact`() {
        assertEquals(ActivityKind.Stationary, policy.kindOf(0f))
        assertEquals(ActivityKind.Stationary, policy.kindOf(0.49f))
        assertEquals(ActivityKind.Walking, policy.kindOf(0.5f))
        assertEquals(ActivityKind.Walking, policy.kindOf(2.49f))
        assertEquals(ActivityKind.Cycling, policy.kindOf(2.5f))
        assertEquals(ActivityKind.Cycling, policy.kindOf(6.99f))
        assertEquals(ActivityKind.Driving, policy.kindOf(7f))
        assertEquals(ActivityKind.Driving, policy.kindOf(40f))
    }

    @Test
    fun `bands must increase, and a policy that says otherwise cannot be built`() {
        listOf(
            { ActivityPolicy(stationaryBelow = 3f, walkingBelow = 2.5f) },
            { ActivityPolicy(walkingBelow = 8f, cyclingBelow = 7f) },
            { ActivityPolicy(stationaryBelow = 0f) }
        ).forEach { build ->
            try {
                build()
                throw AssertionError("an impossible band order was accepted")
            } catch (_: IllegalArgumentException) {
                // expected
            }
        }
    }

    @Test
    fun `a dwell longer than the gap is refused, because such a candidate could never be promoted`() {
        try {
            ActivityPolicy(dwell = Duration.ofSeconds(120), maxGap = Duration.ofSeconds(60))
            throw AssertionError("a dwell that cannot outlive a gap was accepted")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    // ---- degraded evidence is Unknown, not a guess ----------------------------------------------

    @Test
    fun `a mocked, approximate, speedless or stale sample says nothing, and says which`() {
        val now = start.plusSeconds(10)
        assertEquals(
            ActivityKind.Unknown to listOf(EvidenceReason.MockedLocation),
            policy.candidateOf(sample(20f, now, mocked = true), now)
        )
        assertEquals(
            ActivityKind.Unknown to listOf(EvidenceReason.ApproximateLocation),
            policy.candidateOf(sample(20f, now, precise = false), now)
        )
        assertEquals(
            ActivityKind.Unknown to listOf(EvidenceReason.NoSpeedInSample),
            policy.candidateOf(sample(null, now), now)
        )
        // A precise, unmocked sample that is simply old: a position, not a statement about now.
        assertEquals(
            ActivityKind.Unknown to listOf(EvidenceReason.StaleEvidence),
            policy.candidateOf(sample(20f, now), now.plusSeconds(600))
        )
    }

    @Test
    fun `one degraded sample does not erase a good run, it just fails to extend it`() {
        val (established, _) = run(List(8) { 20f })
        assertEquals(ActivityKind.Driving, established.current.kind)
        val now = start.plusSeconds(8 * 15 + 15)
        val after = policy.advance(established, sample(20f, now, mocked = true), now)
        // Still driving: a single mocked sample is not evidence they stopped.
        assertEquals(ActivityKind.Driving, after.state.current.kind)
        assertNull(after.transition)
    }

    // ---- hysteresis ------------------------------------------------------------------------------

    @Test
    fun `noisy samples from cold produce no claim at all, rather than a flapping one`() {
        // The failure mode the phase brief names — "Driving, Walking, Driving, Cycling, Driving" —
        // with alternating speeds every 15s, none holding for the 45s dwell. From a cold start the
        // honest outcome is that nothing is ever adopted: no transitions, and no claim.
        val (state, transitions) = run(listOf(20f, 1.5f, 20f, 4f, 20f, 1f, 20f))
        assertTrue("flapped: $transitions", transitions.isEmpty())
        assertEquals(ActivityKind.Unknown, state.current.kind)
    }

    @Test
    fun `noisy samples cannot dislodge an established reading either`() {
        // The same noise against a reading that has earned its place. It stays, unchanged, and nobody
        // is told anything — which is the case a circle member actually sees.
        val (driving, _) = run(List(8) { 20f })
        assertEquals(ActivityKind.Driving, driving.current.kind)
        val (after, transitions) = run(
            listOf(1.5f, 20f, 4f, 20f, 1f, 20f),
            from = driving,
            startAt = start.plusSeconds(8 * 15)
        )
        assertTrue("flapped: $transitions", transitions.isEmpty())
        assertEquals(ActivityKind.Driving, after.current.kind)
    }

    @Test
    fun `a change is adopted only once it has held for the dwell`() {
        val (driving, _) = run(List(8) { 20f })
        assertEquals(ActivityKind.Driving, driving.current.kind)

        var state = driving
        var at = start.plusSeconds(8 * 15)
        val seen = mutableListOf<ActivityTransition>()
        // Two walking samples 15s apart: 30s of candidacy, short of the 45s dwell.
        repeat(2) {
            at = at.plusSeconds(15)
            val a = policy.advance(state, sample(1.2f, at), at)
            state = a.state
            a.transition?.let { t -> seen += t }
        }
        assertEquals("adopted too early", ActivityKind.Driving, state.current.kind)
        assertTrue(seen.isEmpty())

        // The third sample takes the candidacy past 45s — measured from when walking *first* appeared
        // at +15, so this one has to land at +60 or later, not merely 45s after the second sample.
        at = at.plusSeconds(35)
        val a = policy.advance(state, sample(1.2f, at), at)
        assertEquals(ActivityKind.Walking, a.state.current.kind)
        assertEquals(ActivityTransition(ActivityKind.Driving, ActivityKind.Walking, at), a.transition)
    }

    @Test
    fun `an adopted reading is dated from when the candidate first appeared, not from now`() {
        val (driving, _) = run(List(8) { 20f })
        var state = driving
        var at = start.plusSeconds(8 * 15)
        val firstWalking = at.plusSeconds(15)
        repeat(4) {
            at = at.plusSeconds(15)
            state = policy.advance(state, sample(1.2f, at), at).state
        }
        assertEquals(ActivityKind.Walking, state.current.kind)
        // Honest run length: the reading has been true since the first walking sample, and dating it
        // from the promotion would understate it and so understate its certainty.
        assertEquals(firstWalking, state.current.observedAt)
    }

    @Test
    fun `a candidate that is interrupted has to start over`() {
        val (driving, _) = run(List(8) { 20f })
        var state = driving
        var at = start.plusSeconds(8 * 15)
        // 30s of walking candidacy...
        repeat(2) { at = at.plusSeconds(15); state = policy.advance(state, sample(1.2f, at), at).state }
        assertEquals(ActivityKind.Walking, state.candidate)
        // ...then one driving sample, which agrees with the current reading and clears the candidacy.
        at = at.plusSeconds(15)
        state = policy.advance(state, sample(20f, at), at).state
        assertNull("a candidacy survived a disagreeing sample", state.candidate)
        // So walking has to earn the full dwell again.
        at = at.plusSeconds(15)
        val a = policy.advance(state, sample(1.2f, at), at)
        assertNull(a.transition)
        assertEquals(ActivityKind.Driving, a.state.current.kind)
    }

    // ---- gaps ------------------------------------------------------------------------------------

    @Test
    fun `a gap drops the claim rather than carrying it forward`() {
        val (driving, _) = run(List(8) { 20f })
        assertEquals(ActivityKind.Driving, driving.current.kind)
        val afterSilence = start.plusSeconds(8 * 15 + 600)
        val a = policy.advance(driving, sample(20f, afterSilence), afterSilence)
        // Ten silent minutes: the honest answer is "I don't know", not "still driving". A tunnel, a
        // flat battery and a closed app all look like this.
        assertEquals(ActivityKind.Unknown, a.state.current.kind)
        assertEquals(ActivityCertainty.Low, a.state.current.certainty)
    }

    @Test
    fun `becoming Unknown is not an event, so no transition is published for it`() {
        val (driving, _) = run(List(8) { 20f })
        val afterSilence = start.plusSeconds(8 * 15 + 600)
        val a = policy.advance(driving, sample(20f, afterSilence), afterSilence)
        // A rule that fired on "we stopped knowing" would fire on a tunnel, and its owner would read
        // that as something having happened.
        assertNull(a.transition)
    }

    @Test
    fun `the sample that ends a gap starts the new candidacy, so recovery is not instant either`() {
        val (driving, _) = run(List(8) { 20f })
        val resume = start.plusSeconds(8 * 15 + 600)
        val reset = policy.advance(driving, sample(1.2f, resume), resume).state
        assertEquals(ActivityKind.Walking, reset.candidate)
        assertEquals(resume, reset.candidateSince)
        assertEquals(ActivityKind.Unknown, reset.current.kind)
    }

    // ---- certainty -------------------------------------------------------------------------------

    @Test
    fun `certainty grows with the run, and Unknown never has any`() {
        assertEquals(ActivityCertainty.Low, policy.certaintyFor(ActivityKind.Driving, Duration.ofSeconds(10)))
        assertEquals(ActivityCertainty.Medium, policy.certaintyFor(ActivityKind.Driving, Duration.ofSeconds(45)))
        assertEquals(ActivityCertainty.High, policy.certaintyFor(ActivityKind.Driving, Duration.ofSeconds(90)))
        assertEquals(ActivityCertainty.Low, policy.certaintyFor(ActivityKind.Unknown, Duration.ofHours(1)))
    }

    @Test
    fun `cycling is never High, however long it holds`() {
        // The recorded cost of not taking ACTIVITY_RECOGNITION: a fast walk is about 2 m/s and a slow
        // bicycle about 3, and congested traffic sits in the same band from above. Speed alone cannot
        // separate them, so the model refuses to pretend it can.
        assertEquals(ActivityCertainty.Medium, policy.certaintyFor(ActivityKind.Cycling, Duration.ofHours(2)))
        val (state, _) = run(List(40) { 4f })
        assertEquals(ActivityKind.Cycling, state.current.kind)
        assertEquals(ActivityCertainty.Medium, state.current.certainty)
    }

    @Test
    fun `a reading cannot be constructed that claims more than the model allows`() {
        try {
            ActivityReading(ActivityKind.Cycling, ActivityCertainty.High, start)
            throw AssertionError("high-certainty cycling was accepted")
        } catch (_: IllegalArgumentException) {
        }
        try {
            ActivityReading(ActivityKind.Unknown, ActivityCertainty.High, start)
            throw AssertionError("a confident Unknown was accepted")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun `a long steady drive is High, and says what it is doing`() {
        val (state, transitions) = run(List(20) { 20f })
        assertEquals(ActivityKind.Driving, state.current.kind)
        assertEquals(ActivityCertainty.High, state.current.certainty)
        assertEquals(20f, state.current.speedMps)
        assertEquals(listOf(ActivityKind.Driving), transitions.map { it.to })
    }

    // ---- facts -----------------------------------------------------------------------------------

    private val me = AccountId("acct_me")
    private val circle = CircleId("c_family")

    @Test
    fun `each adopted activity becomes the fact a person would recognise`() {
        val cases = mapOf(
            ActivityKind.Driving to FactKind.DrivingStarted,
            ActivityKind.Walking to FactKind.WalkingStarted,
            ActivityKind.Cycling to FactKind.CyclingStarted,
            ActivityKind.Stationary to FactKind.StationaryDetected
        )
        cases.forEach { (kind, expected) ->
            val fact = ActivityFacts.of(ActivityTransition(ActivityKind.Unknown, kind, start), me, circle, "f1")
            assertEquals(expected, fact!!.kind)
            assertEquals(me, fact.subject)
            assertEquals(circle, fact.circleId)
        }
    }

    @Test
    fun `no fact is produced for becoming Unknown`() {
        assertNull(ActivityFacts.of(ActivityTransition(ActivityKind.Driving, ActivityKind.Unknown, start), me, circle, "f1"))
        assertNull(ActivityFacts.endedDriving(ActivityTransition(ActivityKind.Driving, ActivityKind.Unknown, start), me, circle, "f2"))
    }

    @Test
    fun `stopping driving is its own fact, so a rule need not enumerate what came next`() {
        // "Tell me when Dad stops driving" should not require listing walking, cycling and stationary.
        val ended = ActivityFacts.endedDriving(ActivityTransition(ActivityKind.Driving, ActivityKind.Walking, start), me, circle, "f1")
        assertEquals(FactKind.DrivingEnded, ended!!.kind)
        // And it is not produced when driving was not what ended.
        assertNull(ActivityFacts.endedDriving(ActivityTransition(ActivityKind.Walking, ActivityKind.Stationary, start), me, circle, "f2"))
    }

    @Test
    fun `a fact that names something must carry its reference`() {
        try {
            ActivityFact("f1", FactKind.PlaceEntered, me, circle, start)
            throw AssertionError("a place fact without a place was accepted")
        } catch (_: IllegalArgumentException) {
        }
        // And one that names nothing does not need one.
        assertNotNull(ActivityFact("f1", FactKind.DrivingStarted, me, circle, start))
    }

    @Test
    fun `a chain deepens with each action and stops at the limit`() {
        var fact = ActivityFact("f1", FactKind.DrivingStarted, me, circle, start)
        assertEquals("f1", fact.chainId)
        assertFalse(fact.isTooDeep)
        repeat(ActivityFact.MAX_DEPTH) { i ->
            fact = fact.caused("f-${i + 2}", FactKind.TimeReached, start)
            // The chain is what links them: a new id each time, one chain throughout.
            assertEquals("f1", fact.chainId)
        }
        assertTrue("a chain ran past the depth limit without saying so", fact.isTooDeep)
        assertEquals(ActivityFact.MAX_DEPTH, fact.depth)
    }

    @Test
    fun `no fact carries a coordinate, and a place travels as an id`() {
        val entered = ActivityFact("f1", FactKind.PlaceEntered, me, circle, start, referenceId = "place_home")
        val text = entered.toString()
        // A coordinate is two decimals near each other; the regex that found false positives in the
        // Phase 16 audit is deliberately reused here, minus the timestamp problem, because a fact
        // holds no timestamps in its string beyond the Instant.
        assertFalse(
            "a fact carried something coordinate-shaped: $text",
            Regex("""-?\d{1,3}\.\d{4,}[^0-9]{1,6}-?\d{1,3}\.\d{4,}""").containsMatchIn(text)
        )
        assertEquals("place_home", entered.referenceId)
    }
}
