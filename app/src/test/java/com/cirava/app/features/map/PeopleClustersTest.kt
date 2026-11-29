package com.cirava.app.features.map

import com.cirava.app.core.text.raw
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.location.LocationFreshness
import com.cirava.app.domain.map.MapMarker
import com.cirava.app.domain.map.MarkerKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** People whose markers would overlap are drawn as one group, and only until the map is close enough to part them. */
class PeopleClustersTest {
    private val home = Coordinate(33.70, 73.05)
    private fun north(m: Double) = Coordinate(home.latitude + m / 111_320.0, home.longitude)
    private fun person(id: String, at: Coordinate) = MapMarker(
        id = "member:$id", kind = MarkerKind.Member, coordinate = at, label = id.raw(), freshness = LocationFreshness.Live,
        accuracyRadiusMeters = null, accuracyMode = null, isLastKnown = false, accessibleDescription = id.raw(), account = AccountId(id)
    )

    @Test
    fun `metres per dp halve with each zoom step`() {
        val z15 = metersPerDp(home.latitude, 15f)
        assertEquals(z15 / 2, metersPerDp(home.latitude, 16f), 1e-9)
        assertTrue("about 4 m per dp at zoom 15 near Islamabad: $z15", z15 in 3.5..4.5)
    }

    @Test
    fun `people in one house are one group at street level, and apart when zoomed in close`() {
        val family = listOf(person("ali", home), person("amna", north(5.0)), person("ehsan", north(10.0)), person("samina", north(3000.0)))
        val street = clusterPeople(family, 15f)
        assertEquals(2, street.size)
        assertEquals(listOf("member:ali", "member:amna", "member:ehsan"), street.first { it.isGroup }.members.map { it.id })
        assertEquals(listOf("member:samina"), street.first { !it.isGroup }.members.map { it.id })

        // At zoom 20, 44 dp is about 5.4 m: Ali and Amna (5 m) still overlap, Ehsan (10 m) is his own marker; at 21 (2.7 m) all are apart.
        val close = clusterPeople(family, 20f)
        assertEquals(setOf(listOf("member:ali", "member:amna"), listOf("member:ehsan"), listOf("member:samina")), close.map { g -> g.members.map { it.id } }.toSet())
        assertTrue(clusterPeople(family, 21f).none { it.isGroup })
    }

    @Test
    fun `the same people give the same groups whatever order they arrive in`() {
        val a = listOf(person("b", north(4.0)), person("a", home), person("c", north(2000.0)))
        assertEquals(clusterPeople(a, 15f).map { g -> g.members.map { it.id } }, clusterPeople(a.reversed(), 15f).map { g -> g.members.map { it.id } })
    }

    @Test
    fun `a group's centre is between its people, and a tap zooms two steps closer, no further than the maximum`() {
        val g = PeopleCluster(listOf(person("a", home), person("b", north(10.0))))
        assertEquals(home.latitude + 5.0 / 111_320.0, g.center.latitude, 1e-9)
        assertEquals(17f, zoomToSeparate(15f))
        assertEquals(20f, zoomToSeparate(19.5f))
    }

    @Test
    fun `a group zooming can part is zoomed, one at the same spot is offered by name`() {
        val apart = PeopleCluster(listOf(person("a", home), person("b", north(30.0))))
        assertTrue(separatesByZooming(apart, 15f))
        assertTrue("at the closest zoom there is nowhere further to go", !separatesByZooming(apart, MAX_MAP_ZOOM))
        val sameHouse = PeopleCluster(listOf(person("a", home), person("b", north(1.0))))
        assertTrue("1 m apart never separates: offered by name (two phones, 2026-11-29)", !separatesByZooming(sameHouse, 15f))
    }
}
