package com.cirava.app.features.map

import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.location.cloud.distanceMetersTo
import com.cirava.app.domain.map.MapMarker
import kotlin.math.cos
import kotlin.math.pow

/**
 * People drawn as one marker because, at the current zoom, their own markers would overlap (2026-11-28). Each
 * person still has their own marker the moment they are apart: a cluster is never the only way to see who is where,
 * it is what the map shows until the person zooms in (a tap on it does).
 */
data class PeopleCluster(val members: List<MapMarker>) {
    val center: Coordinate get() = Coordinate(members.map { it.coordinate.latitude }.average(), members.map { it.coordinate.longitude }.average())
    val isGroup: Boolean get() = members.size > 1
}

/** A person marker is about this wide; closer than this on screen, two people overlap. */
internal const val CLUSTER_DISTANCE_DP = 44f

/** Metres covered by one dp at [latitude] and [zoom] (Google's 256-dp world tile). */
internal fun metersPerDp(latitude: Double, zoom: Float): Double =
    156_543.03392 * cos(Math.toRadians(latitude)) / 2.0.pow(zoom.toDouble())

/**
 * Groups [people] whose markers would overlap at [zoom]: each person joins the first group whose first member is
 * within [CLUSTER_DISTANCE_DP] on screen, else starts a new one. Ordered by id, so the same people at the same
 * zoom always give the same groups (no flicker as positions update).
 */
internal fun clusterPeople(people: List<MapMarker>, zoom: Float, distanceDp: Float = CLUSTER_DISTANCE_DP): List<PeopleCluster> {
    val groups = ArrayList<MutableList<MapMarker>>()
    for (p in people.sortedBy { it.id }) {
        val limit = distanceDp * metersPerDp(p.coordinate.latitude, zoom)
        val home = groups.firstOrNull { it.first().coordinate.distanceMetersTo(p.coordinate) <= limit }
        if (home != null) home += p else groups += mutableListOf(p)
    }
    return groups.map { PeopleCluster(it) }
}

/** The zoom that separates a group: two steps closer, at most the map's own maximum. */
internal fun zoomToSeparate(current: Float, max: Float = 20f): Float = (current + 2f).coerceAtMost(max)

/** The closest zoom the map allows. */
internal const val MAX_MAP_ZOOM = 21f

/** True when zooming in further (up to [MAX_MAP_ZOOM]) would draw [group]'s people apart. */
internal fun separatesByZooming(group: PeopleCluster, zoom: Float): Boolean =
    zoom < MAX_MAP_ZOOM && clusterPeople(group.members, MAX_MAP_ZOOM).size > 1
