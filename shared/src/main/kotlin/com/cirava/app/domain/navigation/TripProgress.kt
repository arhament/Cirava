package com.cirava.app.domain.navigation

import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.location.cloud.distanceMetersTo
import kotlin.math.max
import kotlin.math.min

/**
 * How far along the route the person is. Measured **along the route**, never as the
 * straight line to the destination: on a river bend or a motorway loop the straight line
 * is wrong by kilometres and would make both the progress bar and the ETA lie
 * (docs/adr/0043).
 *
 * [offRouteMeters] is the distance from the route itself — the input the reroute policy
 * reads. It is not "the person is lost": accuracy decides that, not geometry.
 */
data class TripProgress(
    /** Where on the route the person is, snapped to the nearest point of the line. */
    val snapped: Coordinate,
    val metresTravelled: Int,
    val metresRemaining: Int,
    val offRouteMeters: Int,
    /** 0.0 at the origin, 1.0 at the destination. Monotonic only as far as the fixes are. */
    val fractionTravelled: Double
) {
    init {
        require(metresTravelled >= 0 && metresRemaining >= 0) { "distances along a route cannot be negative" }
        require(offRouteMeters >= 0) { "a distance from the route cannot be negative" }
        require(fractionTravelled in 0.0..1.0) { "fraction travelled must be within 0..1" }
    }

    override fun toString(): String =
        "TripProgress(travelled=${metresTravelled}m, remaining=${metresRemaining}m, offRoute=${offRouteMeters}m)"
}

/**
 * Route-aware progress from a position and a route's shape. Pure, so a whole journey can
 * be replayed in a test with no device and no provider.
 */
object TripProgressCalculator {

    /**
     * Snaps [position] to the closest point on the route and measures from there. Returns
     * null when the shape is unusable (fewer than two points), because guessing progress
     * from one point is exactly the straight-line mistake this exists to avoid.
     *
     * When the route doubles back near itself the closest segment can be ambiguous;
     * [after] lets the caller pass the last known travelled distance so the match is
     * taken from there onwards, which keeps progress from jumping backwards on a loop.
     */
    fun progress(position: Coordinate, shape: List<Coordinate>, after: Int = 0): TripProgress? {
        if (shape.size < 2) return null
        val cumulative = cumulativeMetres(shape)
        val total = cumulative.last()

        var bestDistance = Double.MAX_VALUE
        var bestSnap = shape.first()
        var bestAlong = 0.0
        for (i in 0 until shape.size - 1) {
            // Skip segments already behind the caller's floor, unless that would skip everything.
            if (cumulative[i + 1] < after && i + 2 < shape.size) continue
            val (snap, alongSegment) = closestOnSegment(position, shape[i], shape[i + 1])
            val distance = position.distanceMetersTo(snap)
            if (distance < bestDistance) {
                bestDistance = distance
                bestSnap = snap
                bestAlong = cumulative[i] + alongSegment
            }
        }

        val travelled = bestAlong.coerceIn(0.0, total)
        return TripProgress(
            snapped = bestSnap,
            metresTravelled = travelled.toInt(),
            metresRemaining = (total - travelled).coerceAtLeast(0.0).toInt(),
            offRouteMeters = bestDistance.toInt(),
            fractionTravelled = if (total <= 0.0) 0.0 else (travelled / total).coerceIn(0.0, 1.0)
        )
    }

    /** Distance from the start of the shape to each point, in metres. */
    fun cumulativeMetres(shape: List<Coordinate>): List<Double> {
        val out = ArrayList<Double>(shape.size)
        var running = 0.0
        out += 0.0
        for (i in 1 until shape.size) {
            running += shape[i - 1].distanceMetersTo(shape[i])
            out += running
        }
        return out
    }

    /**
     * The closest point to [position] on the segment, and how far along the segment it
     * lies in metres. Projected in a local flat frame — over a segment of a few hundred
     * metres the error is far below GPS accuracy, and it avoids a spherical solution the
     * progress bar would not notice.
     */
    private fun closestOnSegment(position: Coordinate, start: Coordinate, end: Coordinate): Pair<Coordinate, Double> {
        val segmentMetres = start.distanceMetersTo(end)
        if (segmentMetres <= 0.0) return start to 0.0
        val latScale = 111_320.0
        val lonScale = 111_320.0 * kotlin.math.cos(Math.toRadians(start.latitude))
        val sx = 0.0
        val sy = 0.0
        val ex = (end.longitude - start.longitude) * lonScale
        val ey = (end.latitude - start.latitude) * latScale
        val px = (position.longitude - start.longitude) * lonScale
        val py = (position.latitude - start.latitude) * latScale
        val dx = ex - sx
        val dy = ey - sy
        val lengthSquared = dx * dx + dy * dy
        if (lengthSquared <= 0.0) return start to 0.0
        val t = min(1.0, max(0.0, ((px - sx) * dx + (py - sy) * dy) / lengthSquared))
        val snap = Coordinate(
            latitude = start.latitude + (end.latitude - start.latitude) * t,
            longitude = start.longitude + (end.longitude - start.longitude) * t
        )
        return snap to segmentMetres * t
    }
}
