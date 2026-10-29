package com.cirava.app.domain.safety

import com.cirava.app.domain.safety.RouteDeviationPolicy.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class RouteDeviationPolicyTest {
    private val p = RouteDeviationPolicy.InitialDefaults
    private val t0 = Instant.parse("2026-10-29T12:00:00Z")
    private fun at(minutes: Long) = t0.plusSeconds(minutes * 60)

    @Test
    fun `far from the route for five minutes raises exactly once`() {
        var s: State = State.OnRoute
        var raised = 0
        for (m in 0L..10L) {
            val step = p.next(s, 800.0, 20.0, at(m)); s = step.state
            if (step.raise) raised++
        }
        assertEquals(1, raised)
        assertTrue(s is State.Deviated)
    }

    @Test
    fun `a short detour is not a deviation`() {
        var s: State = State.OnRoute
        for (m in 0L..3L) s = p.next(s, 800.0, 20.0, at(m)).state.also { }
        val back = p.next(s, 100.0, 20.0, at(4))
        assertEquals(State.OnRoute, back.state)
        assertFalse(back.raise)
    }

    @Test
    fun `a coarse fix proves nothing either way`() {
        val leaving = p.next(State.OnRoute, 800.0, 20.0, at(0)).state
        assertEquals("a coarse fix does not count as returning", leaving, p.next(leaving, 10.0, 500.0, at(1)).state)
        assertEquals("nor as leaving", State.OnRoute, p.next(State.OnRoute, 5000.0, 500.0, at(0)).state)
    }

    @Test
    fun `hysteresis - between the thresholds a deviation stays a deviation`() {
        val deviated = State.Deviated(at(0))
        assertEquals(deviated, p.next(deviated, 400.0, 20.0, at(6)).state)
        assertEquals(State.OnRoute, p.next(deviated, 250.0, 20.0, at(7)).state)
    }

    @Test
    fun `coming back and leaving again starts a new count`() {
        var s: State = State.Leaving(at(0))
        s = p.next(s, 200.0, 20.0, at(3)).state
        assertEquals(State.OnRoute, s)
        s = p.next(s, 800.0, 20.0, at(4)).state
        assertFalse("only four minutes since leaving again", p.next(s, 800.0, 20.0, at(8)).raise)
        assertTrue(p.next(s, 800.0, 20.0, at(9)).raise)
    }
}
