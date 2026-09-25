package com.cirava.app.domain.navigation

import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.location.LocationSample
import com.cirava.app.domain.location.LocationSource
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

/**
 * A whole journey, replayed without a device or a provider: planning, departure, progress
 * along the route, ETA that comes from the device rather than from a paid request,
 * arrival once and only once, and a reroute policy that spends a request only when it is
 * genuinely warranted.
 */
class TripControllerTest {

    private val start = Instant.parse("2026-09-25T09:00:00Z")
    private var now = start
    private val clock = object : Clock() {
        override fun instant(): Instant = now
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId?): Clock = this
    }
    private val me = AccountId("acct_me")

    // A straight-ish route north: four points about 1.1 km apart.
    private val a = Coordinate(31.5200, 74.3500)
    private val b = Coordinate(31.5300, 74.3500)
    private val c = Coordinate(31.5400, 74.3500)
    private val d = Coordinate(31.5500, 74.3500)
    private val shape = listOf(a, b, c, d)
    private val destination = NavigationDestination.atPoint(d, "Office")

    private fun plan(id: String = "r1", duration: Duration = Duration.ofMinutes(20), at: Instant = now) = RoutePlan(
        id = RouteId(id), origin = a, destination = destination, mode = TravelMode.Drive,
        distanceMeters = TripProgressCalculator.cumulativeMetres(shape).last().toInt(),
        duration = duration, polyline = Polyline.encode(shape), computedAt = at
    )

    /** A gateway that counts purchases — the number this phase is about. */
    private class CountingGateway(var answer: RouteOutcome) : RoutePlanningGateway {
        var calls = 0
        val requests = mutableListOf<RouteRequest>()
        override suspend fun plan(request: RouteRequest): RouteOutcome {
            calls++
            requests += request
            return answer
        }
    }

    private class RecordingEffects : TripEffects {
        val collecting = mutableListOf<Boolean>()
        val events = mutableListOf<TripEvent>()
        override suspend fun setCollecting(active: Boolean) { collecting += active }
        override suspend fun publish(event: TripEvent, trip: Trip, eta: EtaSnapshot?) { events += event }
    }

    private fun fix(at: Coordinate, speed: Float? = 12f, accuracy: Float? = 10f) = LocationSample(
        coordinate = at, capturedAt = now, receivedAt = now, accuracyMeters = accuracy, altitudeMeters = null,
        speedMps = speed, bearingDegrees = null, source = LocationSource.Gnss,
        accuracyMode = com.cirava.app.domain.location.LocationAccuracyMode.Precise
    )

    private fun controller(gateway: RoutePlanningGateway, effects: TripEffects) =
        TripController(gateway, effects, clock)

    @Test
    fun `planning offers a route and an eta without starting anything`() = runTest {
        val gateway = CountingGateway(RouteOutcome.Ok(RoutePlanSet(plan(), listOf(plan("r2", Duration.ofMinutes(25))))))
        val effects = RecordingEffects()
        val controller = controller(gateway, effects)

        val snapshot = controller.plan(me, a, destination)
        assertEquals(1, gateway.calls)
        assertEquals(TripState.Planned, snapshot.trip?.state)
        assertEquals(EtaSource.PlannedDuration, snapshot.eta?.source)
        assertEquals(start.plus(Duration.ofMinutes(20)), snapshot.eta?.arrivalAt)
        assertEquals(1, snapshot.routes?.alternatives?.size)
        assertFalse(snapshot.planning)
        // Nothing has been collected and nobody has been told: it is only a plan.
        assertTrue(effects.collecting.isEmpty())
        assertTrue(effects.events.isEmpty())
    }

    @Test
    fun `choosing an alternative costs nothing because it was already paid for`() = runTest {
        val gateway = CountingGateway(RouteOutcome.Ok(RoutePlanSet(plan(), listOf(plan("r2", Duration.ofMinutes(25))))))
        val controller = controller(gateway, RecordingEffects())
        controller.plan(me, a, destination)
        val chosen = controller.choose(RouteId("r2"))
        assertEquals(RouteId("r2"), chosen.trip?.route?.id)
        assertEquals(Duration.ofMinutes(25), chosen.trip?.route?.duration)
        assertEquals(1, gateway.calls)
    }

    @Test
    fun `a planning failure is reported and no trip is invented`() = runTest {
        val gateway = CountingGateway(RouteOutcome.Err(RouteError.NoRouteFound))
        val controller = controller(gateway, RecordingEffects())
        val snapshot = controller.plan(me, a, destination)
        assertNull(snapshot.trip)
        assertEquals(RouteError.NoRouteFound, snapshot.error)
        assertFalse(snapshot.planning)
    }

    @Test
    fun `departure begins collection and the journey progresses without buying anything`() = runTest {
        val gateway = CountingGateway(RouteOutcome.Ok(RoutePlanSet(plan())))
        val effects = RecordingEffects()
        val controller = controller(gateway, effects)
        controller.plan(me, a, destination)
        controller.start()

        assertEquals(listOf(true), effects.collecting)
        assertEquals(listOf(TripEvent.Started), effects.events)
        assertEquals(TripState.Started, controller.current.trip?.state)

        // Thirty fixes up the route: the first makes it Active, and none buys a route.
        var position = a
        repeat(30) { i ->
            now = start.plusSeconds(30L * (i + 1))
            position = Coordinate(a.latitude + 0.0003 * (i + 1), a.longitude)
            controller.onLocation(fix(position))
        }
        val snapshot = controller.current
        assertEquals(TripState.Active, snapshot.trip?.state)
        assertEquals("no route may be bought on a location update", 1, gateway.calls)
        assertNotNull(snapshot.progress)
        assertTrue("progress must advance along the route", snapshot.progress!!.metresTravelled > 500)
        assertEquals(EtaSource.Derived, snapshot.eta?.source)
        assertTrue("the derived eta is computed on the device", snapshot.eta!!.isPresentable(now))
    }

    @Test
    fun `an eta is published at most once a minute, not once a fix`() = runTest {
        val gateway = CountingGateway(RouteOutcome.Ok(RoutePlanSet(plan())))
        val effects = RecordingEffects()
        val controller = controller(gateway, effects)
        controller.plan(me, a, destination)
        controller.start()

        // Twenty fixes, ten seconds apart: 200 seconds of travel.
        repeat(20) { i ->
            now = start.plusSeconds(10L * (i + 1))
            controller.onLocation(fix(Coordinate(a.latitude + 0.0002 * (i + 1), a.longitude)))
        }
        val etaEvents = effects.events.count { it == TripEvent.EtaUpdated }
        assertTrue("expected a handful of eta updates over 200 s, got $etaEvents", etaEvents in 1..4)
        assertTrue("twenty fixes must not be twenty events", etaEvents < 20)
    }

    @Test
    fun `arrival is reported once, completes the trip and releases collection`() = runTest {
        val gateway = CountingGateway(RouteOutcome.Ok(RoutePlanSet(plan())))
        val effects = RecordingEffects()
        val controller = controller(gateway, effects)
        controller.plan(me, a, destination)
        controller.start()

        // Approach, then stop at the destination for several readings.
        now = start.plusSeconds(60); controller.onLocation(fix(c))
        assertEquals(TripState.Active, controller.current.trip?.state)
        now = start.plusSeconds(120); controller.onLocation(fix(d, speed = 0f))
        now = start.plusSeconds(130); controller.onLocation(fix(d, speed = 0f))
        now = start.plusSeconds(140); controller.onLocation(fix(d, speed = 0f))
        now = start.plusSeconds(150); controller.onLocation(fix(d, speed = 0f))

        assertEquals(TripState.Completed, controller.current.trip?.state)
        assertTrue(controller.current.arrival.hasArrived)
        assertEquals("arrival is reported once", 1, effects.events.count { it == TripEvent.Completed })
        assertEquals("collection is released when the trip ends", listOf(true, false), effects.collecting)
    }

    @Test
    fun `driving past the destination does not complete the trip`() = runTest {
        val gateway = CountingGateway(RouteOutcome.Ok(RoutePlanSet(plan())))
        val effects = RecordingEffects()
        val controller = controller(gateway, effects)
        controller.plan(me, a, destination)
        controller.start()
        // Through the destination at speed, then away again.
        listOf(c, d, Coordinate(d.latitude + 0.004, d.longitude)).forEachIndexed { i, at ->
            now = start.plusSeconds(60L * (i + 1))
            controller.onLocation(fix(at, speed = 15f))
        }
        assertFalse(controller.current.arrival.hasArrived)
        assertEquals(0, effects.events.count { it == TripEvent.Completed })
        assertTrue(controller.current.trip?.state?.isLive == true)
    }

    @Test
    fun `wandering off the route buys at most one reroute, and never per fix`() = runTest {
        val gateway = CountingGateway(RouteOutcome.Ok(RoutePlanSet(plan())))
        val effects = RecordingEffects()
        val controller = controller(gateway, effects)
        controller.plan(me, a, destination)
        controller.start()
        now = start.plusSeconds(10)
        controller.onLocation(fix(a))
        val afterPlanning = gateway.calls

        // Two minutes well off the route, a fix every five seconds.
        repeat(24) { i ->
            now = start.plusSeconds(20L + 5L * i)
            controller.onLocation(fix(Coordinate(31.5250, 74.3600)))
        }
        val bought = gateway.calls - afterPlanning
        assertEquals("a sustained deviation buys exactly one reroute inside the cooldown", 1, bought)
        assertEquals(1, effects.events.count { it == TripEvent.Rerouted })
        assertEquals(1, controller.current.trip?.rerouteCount)
        // The reroute asked from where the person actually is, not from the original origin.
        assertTrue(gateway.requests.last().origin != a)
        assertFalse("a reroute must not ask for alternatives", gateway.requests.last().wantAlternatives)
    }

    @Test
    fun `jitter around the deviation threshold buys nothing`() = runTest {
        val gateway = CountingGateway(RouteOutcome.Ok(RoutePlanSet(plan())))
        val controller = controller(gateway, RecordingEffects())
        controller.plan(me, a, destination)
        controller.start()
        val afterPlanning = gateway.calls
        // Alternating on and off the route every five seconds for four minutes.
        repeat(48) { i ->
            now = start.plusSeconds(10L + 5L * i)
            val at = if (i % 2 == 0) Coordinate(31.5250, 74.3560) else Coordinate(31.5250, 74.3500)
            controller.onLocation(fix(at))
        }
        assertEquals("recovering between fixes is not a deviation", afterPlanning, gateway.calls)
    }

    @Test
    fun `a failed reroute keeps the route the person is following`() = runTest {
        val gateway = CountingGateway(RouteOutcome.Ok(RoutePlanSet(plan())))
        val controller = controller(gateway, RecordingEffects())
        controller.plan(me, a, destination)
        controller.start()
        now = start.plusSeconds(10)
        controller.onLocation(fix(a))
        val originalRoute = controller.current.trip?.route?.id

        gateway.answer = RouteOutcome.Err(RouteError.NoNetwork)
        repeat(24) { i ->
            now = start.plusSeconds(20L + 5L * i)
            controller.onLocation(fix(Coordinate(31.5250, 74.3600)))
        }
        assertEquals("the old route must survive a failed reroute", originalRoute, controller.current.trip?.route?.id)
        assertEquals(RouteError.NoNetwork, controller.current.error)
        assertTrue(controller.current.trip?.state?.isLive == true)
    }

    @Test
    fun `cancelling releases collection and tells the people sharing`() = runTest {
        val gateway = CountingGateway(RouteOutcome.Ok(RoutePlanSet(plan())))
        val effects = RecordingEffects()
        val controller = controller(gateway, effects)
        controller.plan(me, a, destination)
        controller.start()
        now = start.plusSeconds(60)
        controller.onLocation(fix(b))
        controller.cancel()

        assertEquals(TripState.Cancelled, controller.current.trip?.state)
        assertEquals(listOf(true, false), effects.collecting)
        assertTrue(effects.events.contains(TripEvent.Cancelled))
        // Nothing keeps ticking after the end.
        val afterCancel = gateway.calls
        now = start.plusSeconds(120)
        controller.onLocation(fix(c))
        assertEquals(afterCancel, gateway.calls)
        assertEquals(TripState.Cancelled, controller.current.trip?.state)
    }

    @Test
    fun `clearing a finished trip keeps nothing`() = runTest {
        val gateway = CountingGateway(RouteOutcome.Ok(RoutePlanSet(plan())))
        val controller = controller(gateway, RecordingEffects())
        controller.plan(me, a, destination)
        controller.start()
        controller.cancel()
        val cleared = controller.clear()
        assertNull(cleared.trip)
        assertNull(cleared.progress)
        assertNull(cleared.eta)
        assertFalse(cleared.arrival.hasArrived)
    }
}
