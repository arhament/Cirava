package com.cirava.app.domain.place

import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.location.cloud.distanceMetersTo
import java.time.Duration
import java.time.Instant

/**
 * Whether this phone is inside a saved place, decided from the fixes it already has.
 *
 * ### Why it is evaluated on the device
 *
 * A place rule must work without the server learning where the place is. The device owns the
 * coordinate, concludes "entered" or "left", and publishes a fact naming the place by **id** —
 * docs/adr/0046 §9.3. Moving the evaluation server-side would mean uploading a geofence, which is
 * uploading the home address of everyone who ever wrote "tell me when I get home".
 *
 * ### Why it is pure
 *
 * No platform geofencing API, no location client, no clock of its own: a state map in, a state map
 * out. The alternative — `GeofencingClient` — was not chosen, and that is a real decision rather than
 * an oversight. It would re-register fences on every saved-place edit, it reports transitions through
 * a broadcast that the app cannot authenticate against a session, and on this project's target phone
 * MIUI silently drops its registrations. Cirava already has a location stream with a sampling policy
 * that was measured; this reads that stream and costs nothing beyond arithmetic per sample.
 *
 * ### Hysteresis, which is the whole difficulty
 *
 * A single radius produces a storm. GPS wanders tens of metres while a phone lies still, so a point
 * near the boundary crosses it repeatedly and a rule fires on each crossing — the "it told me Dad
 * arrived home fourteen times" failure. Two defences, and both are needed:
 *
 *  - **Separate radii.** Entering requires being within [PlaceGeofencePolicy.enterMeters]; leaving
 *    requires being beyond [PlaceGeofencePolicy.exitMeters], which is larger. Between them nothing
 *    changes, so jitter inside the band is silent.
 *  - **Accuracy refusal.** A fix whose own accuracy is worse than the band cannot distinguish inside
 *    from outside, so it is not evidence either way and is ignored rather than averaged in. This is
 *    the same "absence of a claim is not a claim" rule `ActivityFacts` follows for `Unknown`.
 *
 * A dwell requirement is deliberately **not** added. It would delay every arrival by its length, and
 * the two defences above already remove the storm; "tell me when she gets home" arriving two minutes
 * late is a worse product than one that waits for a second confirming fix, which the radii give free.
 */
data class PlaceGeofencePolicy(
    val enterMeters: Double = 120.0,
    val exitMeters: Double = 220.0,
    /**
     * A fix less accurate than this says nothing about the boundary. Set from the band width: the
     * gap between the radii is 100 m, so a fix with a 150 m error could be on either side of it.
     */
    val maxAccuracyMeters: Float = 100f
) {
    init {
        require(exitMeters > enterMeters) { "The exit radius has to be larger, or there is no hysteresis" }
        require(enterMeters > 0) { "A radius has to be positive" }
    }

    companion object {
        val InitialDefaults = PlaceGeofencePolicy()
    }
}

/** Inside, outside, or not yet known. Absent from the map means never evaluated. */
enum class PlaceOccupancy { Inside, Outside }

/**
 * One evaluation step.
 *
 * @param previous what each place was last known to be. A place absent from this map has never been
 *   evaluated, and its **first** evaluation produces no transition — only a starting state. That
 *   matters: a phone that launches at home should not announce an arrival it did not witness.
 */
object PlaceGeofence {

    data class Step(
        val occupancy: Map<PlaceId, PlaceOccupancy>,
        val transitions: List<Crossing>
    )

    data class Crossing(val placeId: PlaceId, val entered: Boolean, val at: Instant)

    fun step(
        places: List<Place>,
        at: Coordinate,
        accuracyMeters: Float,
        now: Instant,
        previous: Map<PlaceId, PlaceOccupancy>,
        policy: PlaceGeofencePolicy = PlaceGeofencePolicy.InitialDefaults
    ): Step {
        // Too vague to place: keep every state exactly as it was and say nothing. Returning the map
        // unchanged rather than clearing it is deliberate -- a tunnel must not read as "left home".
        if (accuracyMeters > policy.maxAccuracyMeters) return Step(previous, emptyList())

        val next = previous.toMutableMap()
        val crossings = mutableListOf<Crossing>()
        for (place in places) {
            val distance = at.distanceMetersTo(place.coordinate)
            val was = previous[place.id]
            val becomes = when {
                distance <= policy.enterMeters -> PlaceOccupancy.Inside
                distance >= policy.exitMeters -> PlaceOccupancy.Outside
                // In the band: whatever it was, it still is. This is the hysteresis.
                else -> was
            } ?: continue

            next[place.id] = becomes
            // No transition on first sight. The state is adopted silently.
            if (was != null && was != becomes) {
                crossings += Crossing(place.id, entered = becomes == PlaceOccupancy.Inside, at = now)
            }
        }
        // A place that was deleted stops being tracked, so its state cannot resurrect later.
        next.keys.retainAll(places.map { it.id }.toSet())
        return Step(next, crossings)
    }

    /**
     * How long an occupancy may be trusted without a fresh fix.
     *
     * Not used to expire state — an old "inside" is still the best thing known — but available to a
     * caller that wants to say "we last checked an hour ago" rather than implying it is current.
     */
    val OCCUPANCY_FRESH: Duration = Duration.ofMinutes(15)
}
