package com.cirava.app.domain.navigation

import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.location.LocationFreshness
import com.cirava.app.domain.location.cloud.distanceMetersTo
import com.cirava.app.domain.place.Place
import com.cirava.app.domain.place.PlaceId
import com.cirava.app.domain.place.PlaceKind
import com.cirava.app.domain.place.PlaceScope
import com.cirava.app.domain.place.PlaceSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import kotlin.coroutines.startCoroutine
import java.time.Instant

/**
 * The judgements Phase 14 must get right whatever the UI does: route-aware progress,
 * an ETA that ages, arrival that does not fire twice, and a reroute policy that refuses
 * to be provoked into a storm.
 */
class NavigationPolicyTest {

    private val now = Instant.parse("2026-09-25T09:00:00Z")
    private val me = AccountId("acct_me")

    // A 4-point route heading north then east, roughly 1.1 km + 0.9 km + 1.1 km.
    private val a = Coordinate(31.5200, 74.3500)
    private val b = Coordinate(31.5300, 74.3500)
    private val c = Coordinate(31.5300, 74.3600)
    private val d = Coordinate(31.5400, 74.3600)
    private val shape = listOf(a, b, c, d)
    private val destination = NavigationDestination.atPoint(d, "Office")

    private fun route(duration: Duration = Duration.ofMinutes(10), computedAt: Instant = now) = RoutePlan(
        id = RouteId("r1"), origin = a, destination = destination, mode = TravelMode.Drive,
        distanceMeters = TripProgressCalculator.cumulativeMetres(shape).last().toInt(),
        duration = duration, polyline = Polyline.encode(shape), computedAt = computedAt
    )

    private fun trip(state: TripState = TripState.Active, reroutes: Int = 0, routeAt: Instant = now) = Trip(
        id = TripId("t1"), subject = me, destination = destination, route = route(computedAt = routeAt),
        state = state, plannedAt = now, startedAt = if (state.isLive) now else null,
        endedAt = if (state.isTerminal) now else null, rerouteCount = reroutes, routeComputedAt = routeAt
    )

    // ---- progress -------------------------------------------------------------------

    @Test
    fun `progress is measured along the route, not as the crow flies`() {
        // Standing at the first corner: the straight line to the destination is far shorter
        // than the remaining route, and the route is what a progress bar must use.
        val atCorner = TripProgressCalculator.progress(b, shape)!!
        val straightLine = b.distanceMetersTo(d).toInt()
        val total = TripProgressCalculator.cumulativeMetres(shape).last().toInt()
        assertTrue(atCorner.metresTravelled in 1050..1170)
        assertTrue(atCorner.metresRemaining in 1900..2100)
        assertTrue("remaining along the route must exceed the straight line", atCorner.metresRemaining > straightLine)
        assertTrue("travelled + remaining must be the route", Math.abs(total - (atCorner.metresTravelled + atCorner.metresRemaining)) <= 30)
        assertTrue(atCorner.offRouteMeters <= 2)
    }

    @Test
    fun `progress at the ends is zero and one`() {
        val start = TripProgressCalculator.progress(a, shape)!!
        assertEquals(0, start.metresTravelled)
        assertEquals(0.0, start.fractionTravelled, 0.01)
        val end = TripProgressCalculator.progress(d, shape)!!
        assertEquals(1.0, end.fractionTravelled, 0.01)
        assertEquals(0, end.metresRemaining)
    }

    @Test
    fun `being off the route is measured as distance from the route`() {
        // ~500 m east of the first leg.
        val off = Coordinate(31.5250, 74.3553)
        val progress = TripProgressCalculator.progress(off, shape)!!
        assertTrue("expected a real deviation, got ${progress.offRouteMeters}", progress.offRouteMeters in 400..600)
    }

    @Test
    fun `a shape with fewer than two points yields no progress rather than a guess`() {
        assertNull(TripProgressCalculator.progress(a, emptyList()))
        assertNull(TripProgressCalculator.progress(a, listOf(a)))
    }

    // ---- ETA ------------------------------------------------------------------------

    @Test
    fun `an eta carries its age and stops being presentable once stale`() {
        val eta = Eta.fromPlan(route(), now)
        assertEquals(EtaSource.PlannedDuration, eta.source)
        assertEquals(now.plus(Duration.ofMinutes(10)), eta.arrivalAt)
        assertEquals(LocationFreshness.Live, eta.freshness(now))
        assertTrue(eta.isPresentable(now.plusSeconds(120)))
        assertEquals(LocationFreshness.Aging, eta.freshness(now.plusSeconds(600)))
        // Past the aging window an ETA is no longer shown as a time.
        assertEquals(LocationFreshness.Stale, eta.freshness(now.plusSeconds(3600)))
        assertFalse(eta.isPresentable(now.plusSeconds(3600)))
    }

    @Test
    fun `a derived eta scales the planned pace by the remaining route`() {
        val plan = route(duration = Duration.ofMinutes(10))
        val halfway = TripProgressCalculator.progress(c, shape)!!
        val derived = Eta.derive(plan, halfway, now)!!
        assertEquals(EtaSource.Derived, derived.source)
        // Two thirds travelled leaves roughly a third of ten minutes.
        assertTrue("remaining was ${derived.remaining}", derived.remaining in Duration.ofMinutes(2)..Duration.ofMinutes(5))
        assertEquals(now.plus(derived.remaining), derived.arrivalAt)
    }

    @Test
    fun `a provider eta is labelled as such and a zero-length route derives nothing`() {
        assertEquals(EtaSource.LiveRoute, Eta.fromProvider(Duration.ofMinutes(7), now).source)
        val empty = route().copy(distanceMeters = 0, duration = Duration.ZERO)
        assertNull(Eta.derive(empty, TripProgressCalculator.progress(a, shape)!!, now))
    }

    // ---- arrival --------------------------------------------------------------------

    private fun evidence(at: Coordinate, accuracy: Float? = 15f, stationary: Boolean? = true, captured: Instant = now) =
        ArrivalEvidence(at, accuracy, captured, stationary)

    @Test
    fun `arrival needs repeated confirmation and then never fires again`() {
        val policy = ArrivalPolicy.Driving
        var state = ArrivalAssessment()
        // First reading inside: close, but one reading is not arrival.
        state = policy.assess(state, d, evidence(d), now)
        assertEquals(ArrivalState.Approaching, state.state)
        // Second consecutive reading confirms it.
        state = policy.assess(state, d, evidence(d), now.plusSeconds(10))
        assertEquals(ArrivalState.Arrived, state.state)
        val decided = state.decidedAt
        // Further readings — even far away — never re-decide an arrival.
        state = policy.assess(state, d, evidence(a), now.plusSeconds(60))
        assertEquals(ArrivalState.Arrived, state.state)
        assertEquals(decided, state.decidedAt)
    }

    @Test
    fun `jitter across the boundary does not arrive and does not fire repeatedly`() {
        val policy = ArrivalPolicy.Driving
        // A point just outside the 80 m radius plus 15 m accuracy, and one just inside.
        val outside = Coordinate(d.latitude + 0.0020, d.longitude)
        var state = ArrivalAssessment()
        var arrivals = 0
        repeat(12) { i ->
            val at = if (i % 2 == 0) outside else d
            state = policy.assess(state, d, evidence(at, stationary = false), now.plusSeconds(i * 10L))
            if (state.state == ArrivalState.Arrived) arrivals++
        }
        assertEquals("moving through, never settled: no arrival", 0, arrivals)
    }

    @Test
    fun `driving past the door is not arriving`() {
        val policy = ArrivalPolicy.Driving
        var state = ArrivalAssessment()
        repeat(4) { i -> state = policy.assess(state, d, evidence(d, stationary = false), now.plusSeconds(i * 5L)) }
        assertEquals(ArrivalState.Approaching, state.state)
        // Stopping there confirms it.
        state = policy.assess(state, d, evidence(d, stationary = true), now.plusSeconds(40))
        assertEquals(ArrivalState.Arrived, state.state)
    }

    @Test
    fun `a poor or stale fix near the destination is uncertain, never arrived`() {
        val policy = ArrivalPolicy.Driving
        val poor = policy.assess(ArrivalAssessment(), d, evidence(d, accuracy = 400f), now)
        assertEquals(ArrivalState.Uncertain, poor.state)
        val stale = policy.assess(ArrivalAssessment(), d, evidence(d, captured = now.minusSeconds(600)), now)
        assertEquals(ArrivalState.Uncertain, stale.state)
        // Far away with a bad fix is simply still approaching.
        assertEquals(ArrivalState.Approaching, policy.assess(ArrivalAssessment(), d, evidence(a, accuracy = 400f), now).state)
    }

    @Test
    fun `accuracy widens the radius so a coarse fix is judged fairly`() {
        val policy = ArrivalPolicy(radiusMeters = 30, confirmations = 1, requireStationary = false)
        val at = Coordinate(d.latitude + 0.0005, d.longitude) // ~55 m away
        assertEquals(ArrivalState.Approaching, policy.assess(ArrivalAssessment(), d, evidence(at, accuracy = 5f), now).state)
        assertEquals(ArrivalState.Arrived, policy.assess(ArrivalAssessment(), d, evidence(at, accuracy = 60f), now).state)
    }

    @Test
    fun `walking uses a tighter radius and does not demand stillness`() {
        assertEquals(ArrivalPolicy.Walking, ArrivalPolicy.forMode(TravelMode.Walk))
        assertEquals(ArrivalPolicy.Walking, ArrivalPolicy.forMode(TravelMode.Cycle))
        assertEquals(ArrivalPolicy.Driving, ArrivalPolicy.forMode(TravelMode.Drive))
        assertFalse(ArrivalPolicy.Walking.requireStationary)
        assertTrue(ArrivalPolicy.Walking.radiusMeters < ArrivalPolicy.Driving.radiusMeters)
    }

    // ---- reroute --------------------------------------------------------------------

    private fun offRoute(metres: Int) = TripProgress(
        snapped = b, metresTravelled = 1000, metresRemaining = 2000, offRouteMeters = metres, fractionTravelled = 0.33
    )

    @Test
    fun `on the route, nothing is spent`() {
        val decision = ReroutePolicy.InitialDefaults.decide(trip(), offRoute(20), offRouteSince = null, now = now)
        assertEquals(RerouteDecision.Hold(RerouteDecision.HoldReason.OnRoute), decision)
    }

    @Test
    fun `a deviation must persist before it costs a request`() {
        val policy = ReroutePolicy.InitialDefaults
        val since = now
        assertEquals(
            RerouteDecision.Hold(RerouteDecision.HoldReason.NotYetPersistent),
            policy.decide(trip(routeAt = now.minusSeconds(600)), offRoute(300), offRouteSince = since, now = now.plusSeconds(10))
        )
        assertEquals(
            RerouteDecision.Reroute(RerouteReason.OffRoute),
            policy.decide(trip(routeAt = now.minusSeconds(600)), offRoute(300), offRouteSince = since, now = now.plusSeconds(45))
        )
    }

    @Test
    fun `weaving around the threshold cannot cause a reroute storm`() {
        val policy = ReroutePolicy.InitialDefaults
        var since: Instant? = null
        var routeAt = now
        var reroutes = 0
        // Five minutes of readings alternating either side of the 120 m threshold, every 5 s.
        for (i in 0 until 60) {
            val at = now.plusSeconds(i * 5L)
            val progress = offRoute(if (i % 2 == 0) 300 else 40)
            since = policy.offRouteSince(since, progress, at)
            val decision = policy.decide(trip(reroutes = reroutes, routeAt = routeAt), progress, since, at)
            if (decision is RerouteDecision.Reroute) {
                reroutes++
                routeAt = at
                since = null
            }
        }
        assertEquals("recovering between readings must never look persistent", 0, reroutes)
    }

    @Test
    fun `a sustained deviation reroutes once, then the cooldown holds`() {
        val policy = ReroutePolicy.InitialDefaults
        var since: Instant? = null
        var routeAt = now
        var reroutes = 0
        val firing = mutableListOf<Instant>()
        for (i in 0 until 90) {
            val at = now.plusSeconds(i * 5L) // 7.5 minutes
            val progress = offRoute(300) // never recovers
            since = policy.offRouteSince(since, progress, at)
            val decision = policy.decide(trip(reroutes = reroutes, routeAt = routeAt), progress, since, at)
            if (decision is RerouteDecision.Reroute) {
                reroutes++
                routeAt = at
                firing += at
                since = at // still off the new route
            }
        }
        // 7.5 minutes of continuous deviation with a 2-minute cooldown: a handful, not a storm.
        assertTrue("fired $reroutes times at $firing", reroutes in 2..4)
        firing.zipWithNext { a, b -> assertTrue("cooldown honoured", Duration.between(a, b) >= Duration.ofMinutes(2)) }
    }

    @Test
    fun `only an active trip reroutes, and the per-trip cap is absolute`() {
        val policy = ReroutePolicy.InitialDefaults
        listOf(TripState.Planned, TripState.Started, TripState.Arriving).forEach { state ->
            assertEquals(
                "$state must not reroute",
                RerouteDecision.Hold(RerouteDecision.HoldReason.NotTravelling),
                policy.decide(trip(state), offRoute(400), now.minusSeconds(120), now)
            )
        }
        assertEquals(
            RerouteDecision.Hold(RerouteDecision.HoldReason.BudgetSpent),
            policy.decide(trip(reroutes = 8, routeAt = now.minusSeconds(600)), offRoute(400), now.minusSeconds(120), now)
        )
    }

    @Test
    fun `a changed destination reroutes immediately but still respects the cap`() {
        val policy = ReroutePolicy.InitialDefaults
        assertEquals(
            RerouteDecision.Reroute(RerouteReason.DestinationChanged),
            policy.decide(trip(TripState.Planned), offRoute(0), null, now, destinationChanged = true)
        )
        assertEquals(
            RerouteDecision.Hold(RerouteDecision.HoldReason.BudgetSpent),
            policy.decide(trip(reroutes = 8), offRoute(0), null, now, destinationChanged = true)
        )
    }

    @Test
    fun `a route old enough to be worthless is refreshed even while on it`() {
        val policy = ReroutePolicy.InitialDefaults
        assertEquals(
            RerouteDecision.Reroute(RerouteReason.RouteStale),
            policy.decide(trip(routeAt = now.minusSeconds(3600)), offRoute(10), null, now)
        )
    }

    // ---- destinations ---------------------------------------------------------------

    @Test
    fun `a saved place becomes a destination that remembers which place it was`() {
        val place = Place(
            PlaceId("p1"), me, PlaceScope.Private, "Home", a, "1 Road",
            PlaceSource.UserCreated, now, now, PlaceKind.Home
        )
        val destination = NavigationDestination.of(place)
        assertEquals("Home", destination.label)
        assertEquals(DestinationSource.SavedPlace, destination.source)
        assertEquals("p1", destination.placeId)
        assertEquals("1 Road", destination.address)
        assertNull(destination.snapshotAt)
        assertFalse(destination.isSnapshotStale(now.plusSeconds(100_000)))
    }

    @Test
    fun `a member destination is a position at a moment and says when it goes stale`() {
        val sara = AccountId("acct_sara")
        val destination = NavigationDestination.ofMember(sara, a, capturedAt = now)
        assertEquals(DestinationSource.Member, destination.source)
        assertEquals(sara, destination.member)
        assertFalse(destination.isSnapshotStale(now.plusSeconds(60)))
        assertTrue(destination.isSnapshotStale(now.plusSeconds(600)))
    }

    @Test
    fun `a destination never prints a coordinate, and impossible ones are refused`() {
        val printed = NavigationDestination.atPoint(a, "Dropped point").toString()
        assertFalse(printed, printed.contains("31.5"))
        // A member source without a member, and a snapshot on a fixed place.
        assertThrows(IllegalArgumentException::class.java) {
            NavigationDestination("x", a, DestinationSource.Member)
        }
        assertThrows(IllegalArgumentException::class.java) {
            NavigationDestination("x", a, DestinationSource.MapPoint, snapshotAt = now)
        }
        assertThrows(IllegalArgumentException::class.java) { NavigationDestination("  ", a, DestinationSource.MapPoint) }
    }

    @Test
    fun `an event destination names its gathering, and only an event destination may`() {
        val event = NavigationDestination("The hall", a, DestinationSource.Event, gatheringId = "gathering_1")
        assertEquals("gathering_1", event.gatheringId)

        // The link is what makes a gathering's attendees able to see somebody on their way, so
        // it must not exist without the source that means it, or be missing from one that does.
        assertThrows(IllegalArgumentException::class.java) {
            NavigationDestination("The hall", a, DestinationSource.Event)
        }
        assertThrows(IllegalArgumentException::class.java) {
            NavigationDestination("The hall", a, DestinationSource.SavedPlace, gatheringId = "gathering_1")
        }
    }

    // ---- route plans ----------------------------------------------------------------

    @Test
    fun `the cache key is the question, so a slightly moved origin reuses the answer`() {
        val request = RouteRequest(origin = a, destination = destination)
        val nudged = request.copy(origin = Coordinate(a.latitude + 0.00002, a.longitude))
        assertEquals(request.cacheKey(), nudged.cacheKey())
        // A different mode, preference or destination is a different question.
        assertTrue(request.cacheKey() != request.copy(mode = TravelMode.Walk).cacheKey())
        assertTrue(request.cacheKey() != request.copy(avoidTolls = true).cacheKey())
        assertTrue(request.cacheKey() != request.copy(wantAlternatives = true).cacheKey())
        assertTrue(request.cacheKey() != request.copy(destination = NavigationDestination.atPoint(b)).cacheKey())
        assertFalse(request.toString(), request.toString().contains("31.5"))
    }

    @Test
    fun `choosing an alternative makes it primary without losing the others`() {
        val primary = route()
        val second = primary.copy(id = RouteId("r2"), duration = Duration.ofMinutes(12))
        val third = primary.copy(id = RouteId("r3"), duration = Duration.ofMinutes(15))
        val set = RoutePlanSet(primary, listOf(second, third))
        assertEquals(3, set.all.size)
        val chosen = set.withPrimary(RouteId("r2"))
        assertEquals(RouteId("r2"), chosen.primary.id)
        assertEquals(setOf(RouteId("r1"), RouteId("r3")), chosen.alternatives.map { it.id }.toSet())
        // An unknown id changes nothing.
        assertEquals(chosen, chosen.withPrimary(RouteId("nope")))
        assertThrows(IllegalArgumentException::class.java) { RoutePlanSet(primary, listOf(primary)) }
        assertThrows(IllegalArgumentException::class.java) { RoutePlanSet(primary, listOf(second.copy(mode = TravelMode.Walk))) }
    }

    @Test
    fun `an unconfigured gateway says so and sends nothing`() {
        // The shared core carries no coroutines library by design (docs/adr/0031), and this
        // gateway never suspends, so the continuation completes in place.
        val outcome = blocking { UnavailableRoutePlanningGateway.plan(RouteRequest(origin = a, destination = destination)) }
        assertEquals(RouteOutcome.Err(RouteError.NotConfigured), outcome)
    }

    private fun <T> blocking(block: suspend () -> T): T {
        var result: Result<T>? = null
        block.startCoroutine(kotlin.coroutines.Continuation(kotlin.coroutines.EmptyCoroutineContext) { result = it })
        return checkNotNull(result) { "a non-suspending gateway must complete in place" }.getOrThrow()
    }

    @Test
    fun `a route plan exposes its shape and refuses impossible numbers`() {
        assertEquals(shape.size, route().shape().size)
        assertNotNull(route().arrivalIfStartingAt(now))
        assertThrows(IllegalArgumentException::class.java) { route().copy(distanceMeters = -1) }
        assertThrows(IllegalArgumentException::class.java) { route().copy(duration = Duration.ofSeconds(-1)) }
        assertThrows(IllegalArgumentException::class.java) { RouteId("") }
    }
}
