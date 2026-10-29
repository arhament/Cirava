package com.cirava.app.domain.safety

import java.time.Duration
import java.time.Instant

/**
 * Whether somebody on a watched journey has left the route they set out on (docs/adr/0047).
 *
 * Fed one fix at a time with the fix's distance from the **reference** route — the route as it was
 * when the watch started, not the current one, because every reroute would otherwise reset it.
 * Pure: the caller keeps the returned [State] and passes it back with the next fix.
 *
 * INITIAL POLICY DEFAULTS — SUBJECT TO UX VALIDATION.
 */
data class RouteDeviationPolicy(
    val leaveMeters: Double = 500.0,
    val returnMeters: Double = 300.0,
    val persistence: Duration = Duration.ofMinutes(5),
    /** A fix coarser than this says nothing either way. */
    val maxAccuracyMeters: Double = 100.0
) {
    init {
        require(returnMeters < leaveMeters) { "hysteresis: return inside the leave threshold" }
    }

    sealed interface State {
        /** On the route, or not yet sure enough to say otherwise. */
        data object OnRoute : State

        /** Beyond [leaveMeters] since [since]; not yet for [persistence]. */
        data class Leaving(val since: Instant) : State

        /** Deviated, and said so. Stays here until the person comes back within [returnMeters]. */
        data class Deviated(val since: Instant) : State
    }

    data class Step(val state: State, val raise: Boolean)

    fun next(state: State, offRouteMeters: Double, accuracyMeters: Double, at: Instant): Step {
        // A coarse fix is evidence of nothing: neither deviating nor returning.
        if (accuracyMeters > maxAccuracyMeters || offRouteMeters.isNaN()) return Step(state, raise = false)
        return when (state) {
            State.OnRoute ->
                if (offRouteMeters > leaveMeters) Step(State.Leaving(at), raise = false) else Step(State.OnRoute, raise = false)
            is State.Leaving -> when {
                offRouteMeters <= returnMeters -> Step(State.OnRoute, raise = false)
                offRouteMeters > leaveMeters && Duration.between(state.since, at) >= persistence -> Step(State.Deviated(state.since), raise = true)
                // Between the two thresholds, or not yet long enough: keep counting from the first fix.
                else -> Step(state, raise = false)
            }
            is State.Deviated ->
                if (offRouteMeters <= returnMeters) Step(State.OnRoute, raise = false) else Step(state, raise = false)
        }
    }

    companion object {
        val InitialDefaults = RouteDeviationPolicy()
    }
}
