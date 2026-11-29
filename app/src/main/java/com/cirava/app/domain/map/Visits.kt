package com.cirava.app.domain.map

import com.cirava.app.core.text.UiText
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.location.cloud.distanceMetersTo
import java.time.Duration
import java.time.Instant

/** One point of somebody's trail, as the server returned it (2026-11-29). */
data class TrailPoint(val at: Instant, val coordinate: Coordinate, val approximate: Boolean)

/** A stretch of time somebody stayed in one place: [from] to [to], around [center]. */
data class Stay(val from: Instant, val to: Instant, val center: Coordinate, val approximate: Boolean) {
    val duration: Duration get() = Duration.between(from, to)
}

/** A stay with the words for where it was: a saved place this viewer can see, else an address, else neither. */
data class LabeledStay(val stay: Stay, val place: UiText?, val address: String?)

/** What the person screen shows of somebody's recent places. */
sealed interface PersonHistory {
    data object Loading : PersonHistory
    /** Not shared with this viewer, or not reachable now: said, not guessed. */
    data object Unavailable : PersonHistory
    /** [since] is where the trail begins: when they started sharing with this viewer, or a day ago. Newest first. */
    data class Loaded(val since: Instant, val stays: List<LabeledStay>) : PersonHistory
}

/**
 * Stops from a trail (2026-11-29). Consecutive points within [SAME_PLACE_METERS] of the group's centre are one place
 * ([SAME_AREA_METERS] when any point is approximate: those are blurred to about a neighbourhood on purpose, and a
 * street-level stop from them would be a claim nobody shared). A group counts when it spans at least [MIN_STAY].
 * Pure, so it is tested without a server.
 */
object Visits {
    const val SAME_PLACE_METERS = 200.0
    const val SAME_AREA_METERS = 2_000.0
    val MIN_STAY: Duration = Duration.ofMinutes(10)

    fun stays(points: List<TrailPoint>, minStay: Duration = MIN_STAY): List<Stay> {
        val out = mutableListOf<Stay>()
        var group = mutableListOf<TrailPoint>()
        fun close() {
            if (group.isNotEmpty() && Duration.between(group.first().at, group.last().at) >= minStay) {
                out += Stay(group.first().at, group.last().at, centre(group), group.any { it.approximate })
            }
            group = mutableListOf()
        }
        for (p in points.sortedBy { it.at }) {
            if (group.isNotEmpty()) {
                val radius = if (p.approximate || group.any { it.approximate }) SAME_AREA_METERS else SAME_PLACE_METERS
                if (centre(group).distanceMetersTo(p.coordinate) > radius) close()
            }
            group += p
        }
        close()
        return out.reversed()
    }

    private fun centre(points: List<TrailPoint>) =
        Coordinate(points.sumOf { it.coordinate.latitude } / points.size, points.sumOf { it.coordinate.longitude } / points.size)
}
