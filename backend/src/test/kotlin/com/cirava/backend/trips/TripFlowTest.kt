package com.cirava.backend.trips

import com.cirava.backend.Backend
import com.cirava.backend.notifications.LocalSinkEmailProvider
import com.cirava.backend.testing.IdentityClient
import com.cirava.backend.testing.IdentityClient.auth
import com.cirava.backend.testing.IdentityClient.parse
import com.cirava.backend.testing.MutableClock
import com.cirava.backend.testing.TestInfra
import com.cirava.contract.v1.CircleMutationResponse
import com.cirava.contract.v1.CircleTripsResponse
import com.cirava.contract.v1.CreateCircleRequest
import com.cirava.contract.v1.CreateInvitationRequest
import com.cirava.contract.v1.CreateInvitationResponse
import com.cirava.contract.v1.CreateLocationGrantRequest
import com.cirava.contract.v1.InvitationTokenRequest
import com.cirava.contract.v1.SessionGrant
import com.cirava.contract.v1.StartTripRequest
import com.cirava.contract.v1.TripEtaSources
import com.cirava.contract.v1.TripResponse
import com.cirava.contract.v1.TripStates
import com.cirava.contract.v1.UpdateTripRequest
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.KSerializer
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.time.Instant
import java.util.UUID

/**
 * Shared trips end to end (docs/adr/0043). What these tests are really checking is the
 * promise the feature is sold on: a trip is visible to the circles its traveller chose and
 * to nobody else, it stops being visible the moment they say so, and what travels over the
 * wire is a label and an ETA rather than a route.
 *
 * One backend serves the class; a backend per test would be a connection pool and a Ktor
 * application per test.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TripFlowTest {

    private val sink = LocalSinkEmailProvider()
    /** The backend clock is frozen, so times come from it and expiry is reached by advancing it. */
    private val clock = MutableClock()
    private val backend: Backend = TestInfra.backend(clock, email = sink)
    private val json = IdentityClient.json

    @BeforeEach
    fun clean() { runBlocking { TestInfra.clear(backend.db) }; TestInfra.clearRedis(); sink.clear() }

    @AfterAll
    fun close() = backend.close()

    private fun HttpRequestBuilder.idempotent() = header("Idempotency-Key", UUID.randomUUID().toString())

    private suspend fun <T> HttpClient.mutate(path: String, grant: SessionGrant, serializer: KSerializer<T>? = null, body: T? = null): HttpResponse =
        post(path) { auth(grant); idempotent(); contentType(ContentType.Application.Json); setBody(if (serializer != null && body != null) json.encodeToString(serializer, body) else "{}") }

    private suspend fun signIn(client: HttpClient, name: String) =
        IdentityClient.signIn(client, sink, "$name@example.com", IdentityClient.device("device-trip-$name-1", name)).session

    private suspend fun HttpClient.family(owner: SessionGrant, vararg others: SessionGrant): String {
        val circle = mutate("/v1/circles", owner, CreateCircleRequest.serializer(), CreateCircleRequest("Family", "Permanent"))
            .parse(CircleMutationResponse.serializer()).view.circle.circleId
        for (other in others) {
            val inv = mutate("/v1/circles/$circle/invitations", owner, CreateInvitationRequest.serializer(), CreateInvitationRequest(other.accountId))
                .parse(CreateInvitationResponse.serializer())
            val accepted = mutate("/v1/invitations/accept", other, InvitationTokenRequest.serializer(), InvitationTokenRequest(inv.token))
            assertEquals(HttpStatusCode.OK, accepted.status, accepted.bodyAsText())
        }
        return circle
    }

    private suspend fun HttpClient.startTrip(
        grant: SessionGrant, tripId: String, shareWith: List<String> = emptyList(), label: String = "The clinic", shareUntil: Instant? = null
    ): HttpResponse = post("/v1/trips") {
        auth(grant); contentType(ContentType.Application.Json)
        setBody(json.encodeToString(StartTripRequest.serializer(), StartTripRequest(
            tripId = tripId, destinationLabel = label, startedAt = clock.instant(),
            shareWith = shareWith, shareUntil = shareUntil
        )))
    }

    private suspend fun HttpClient.progress(
        grant: SessionGrant, tripId: String, state: String, etaAt: Instant? = clock.instant().plusSeconds(1200),
        source: String? = TripEtaSources.LIVE_ROUTE, remainingSeconds: Int? = 600, fraction: Float? = 0.4f
    ): HttpResponse = post("/v1/trips/$tripId/progress") {
        auth(grant); contentType(ContentType.Application.Json)
        setBody(json.encodeToString(UpdateTripRequest.serializer(), UpdateTripRequest(
            state = state, updatedAt = clock.instant().plusSeconds(300), etaAt = etaAt, etaSource = source,
            etaComputedAt = if (etaAt == null) null else clock.instant().plusSeconds(300),
            remainingSeconds = remainingSeconds, progressFraction = fraction
        )))
    }

    private suspend fun HttpClient.trips(grant: SessionGrant, circle: String): CircleTripsResponse {
        val r = get("/v1/circles/$circle/trips") { auth(grant) }
        assertEquals(HttpStatusCode.OK, r.status, r.bodyAsText())
        return r.parse(CircleTripsResponse.serializer())
    }

    @Test
    fun `a trip is visible to the circle it was shared with and to no other`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben"); val cy = signIn(client, "cy")
        val family = client.family(ana, ben)
        val work = client.family(ana, cy)
        val tripId = UUID.randomUUID().toString()

        val started = client.startTrip(ana, tripId, shareWith = listOf(family))
        assertEquals(HttpStatusCode.Created, started.status, started.bodyAsText())
        val trip = started.parse(TripResponse.serializer()).trip
        assertEquals(TripStates.STARTED, trip.state)
        assertEquals("The clinic", trip.destinationLabel)

        assertEquals(listOf(tripId), client.trips(ben, family).trips.map { it.tripId }, "the chosen circle sees it")
        assertTrue(client.trips(cy, work).trips.isEmpty(), "a circle that was not chosen sees nothing")
    }

    @Test
    fun `sharing a trip is not sharing a location, in either direction`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val tripId = UUID.randomUUID().toString()

        // A location grant alone shows Ben no trip.
        val grantResponse = client.post("/v1/circles/$family/location-grants") {
            auth(ana); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(CreateLocationGrantRequest.serializer(), CreateLocationGrantRequest(ben.accountId, null)))
        }
        assertEquals(HttpStatusCode.Created, grantResponse.status, grantResponse.bodyAsText())
        client.startTrip(ana, tripId, shareWith = emptyList())
        assertTrue(client.trips(ben, family).trips.isEmpty(), "a location grant is not a trip share")

        // And a trip share shows him no location he was not separately given.
        val second = UUID.randomUUID().toString()
        val shared = client.startTrip(ana, second, shareWith = listOf(family))
        assertEquals(HttpStatusCode.Created, shared.status, shared.bodyAsText())
        val visible = client.trips(ben, family).trips
        assertEquals(listOf(second), visible.map { it.tripId })
    }

    @Test
    fun `what crosses the wire is a label and an eta, never a route`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val tripId = UUID.randomUUID().toString()
        client.startTrip(ana, tripId, shareWith = listOf(family))
        assertEquals(HttpStatusCode.OK, client.progress(ana, tripId, TripStates.ACTIVE).status)

        val body = client.get("/v1/circles/$family/trips") { auth(ben) }.bodyAsText()
        val trip = json.decodeFromString(CircleTripsResponse.serializer(), body).trips.single()
        assertEquals(TripStates.ACTIVE, trip.state)
        assertNotNull(trip.etaAt)
        assertEquals(TripEtaSources.LIVE_ROUTE, trip.etaSource)
        assertEquals(600, trip.remainingSeconds)
        // The response is inspected as text, so a field added later that carries geometry fails here.
        for (forbidden in listOf("polyline", "latitude", "longitude", "coordinate", "waypoint", "encoded")) {
            assertFalse(body.contains(forbidden, ignoreCase = true), "a trip response must not carry $forbidden: $body")
        }
    }

    @Test
    fun `revoking one circle's share stops that circle and leaves the trip running`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben"); val cy = signIn(client, "cy")
        val family = client.family(ana, ben)
        val work = client.family(ana, cy)
        val tripId = UUID.randomUUID().toString()
        client.startTrip(ana, tripId, shareWith = listOf(family, work))
        assertEquals(1, client.trips(ben, family).trips.size)
        assertEquals(1, client.trips(cy, work).trips.size)

        val revoked = client.delete("/v1/trips/$tripId/shares/$family") { auth(ana) }
        assertEquals(HttpStatusCode.NoContent, revoked.status, revoked.bodyAsText())

        assertTrue(client.trips(ben, family).trips.isEmpty(), "the withdrawn circle stops seeing it at once")
        assertEquals(1, client.trips(cy, work).trips.size, "the other circle is untouched")
        // The trip itself is still running, so the traveller can carry on and still be seen by Cy.
        assertEquals(HttpStatusCode.OK, client.progress(ana, tripId, TripStates.ACTIVE).status)
        assertTrue(client.trips(ben, family).trips.isEmpty(), "a revoked share does not come back on the next report")
    }

    @Test
    fun `a share cannot be revoked by anyone but the traveller`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val tripId = UUID.randomUUID().toString()
        client.startTrip(ana, tripId, shareWith = listOf(family))

        // Ben can see it, which is exactly why he must not be able to end Ana's sharing for her.
        assertEquals(1, client.trips(ben, family).trips.size)
        val attempt = client.delete("/v1/trips/$tripId/shares/$family") { auth(ben) }
        assertEquals(HttpStatusCode.Forbidden, attempt.status, attempt.bodyAsText())
        assertEquals(1, client.trips(ben, family).trips.size)
    }

    @Test
    fun `only the traveller reports progress, and a finished trip stops being visible`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val tripId = UUID.randomUUID().toString()
        client.startTrip(ana, tripId, shareWith = listOf(family))

        val impostor = client.progress(ben, tripId, TripStates.ACTIVE)
        assertEquals(HttpStatusCode.Forbidden, impostor.status, impostor.bodyAsText())

        assertEquals(HttpStatusCode.OK, client.progress(ana, tripId, TripStates.ACTIVE).status)
        val arrived = client.progress(ana, tripId, TripStates.COMPLETED, etaAt = null, source = null, remainingSeconds = 0, fraction = 1f)
        assertEquals(HttpStatusCode.OK, arrived.status, arrived.bodyAsText())
        assertTrue(client.trips(ben, family).trips.isEmpty(), "an arrival ends the sharing, it does not freeze a last position")

        // And a finished trip takes no further reports.
        val after = client.progress(ana, tripId, TripStates.ACTIVE)
        assertEquals(HttpStatusCode.Conflict, after.status, after.bodyAsText())
    }

    @Test
    fun `an impossible state change is refused rather than stored`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val tripId = UUID.randomUUID().toString()
        client.startTrip(ana, tripId)
        // Started has no path to Planned in the domain's transition table.
        val backwards = client.progress(ana, tripId, TripStates.PLANNED)
        assertEquals(HttpStatusCode.BadRequest, backwards.status, backwards.bodyAsText())
        val nonsense = client.progress(ana, tripId, "Teleporting")
        assertEquals(HttpStatusCode.BadRequest, nonsense.status, nonsense.bodyAsText())
    }

    /**
     * Every bound the table enforces is also refused by the service, so a malformed report is a
     * 400 that says what is wrong rather than a constraint violation surfacing as "something went
     * wrong on our side". A 500 here would be the server blaming itself for a client's mistake.
     */
    @Test
    fun `a malformed report is refused as a bad request, never as a server error`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val tripId = UUID.randomUUID().toString()
        client.startTrip(ana, tripId)

        // An ETA without the time it was computed: its freshness could not be judged.
        val noComputedAt = client.post("/v1/trips/$tripId/progress") {
            auth(ana); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(UpdateTripRequest.serializer(), UpdateTripRequest(
                state = TripStates.ACTIVE, updatedAt = clock.instant(), etaAt = clock.instant().plusSeconds(600),
                etaSource = TripEtaSources.LIVE_ROUTE, etaComputedAt = null
            )))
        }
        assertEquals(HttpStatusCode.BadRequest, noComputedAt.status, noComputedAt.bodyAsText())

        // Values past the table's bounds.
        for (bad in listOf(
            UpdateTripRequest(state = TripStates.ACTIVE, updatedAt = clock.instant(), remainingSeconds = 99_999_999),
            UpdateTripRequest(state = TripStates.ACTIVE, updatedAt = clock.instant(), remainingMeters = 999_999_999),
            UpdateTripRequest(state = TripStates.ACTIVE, updatedAt = clock.instant(), progressFraction = 4f),
            UpdateTripRequest(state = TripStates.ACTIVE, updatedAt = clock.instant(), progressFraction = -1f)
        )) {
            val r = client.post("/v1/trips/$tripId/progress") {
                auth(ana); contentType(ContentType.Application.Json)
                setBody(json.encodeToString(UpdateTripRequest.serializer(), bad))
            }
            assertEquals(HttpStatusCode.BadRequest, r.status, "expected a 400 for $bad, got ${r.bodyAsText()}")
        }
    }

    /**
     * A start time from a device with a wrong clock is refused. It is not tidiness: a trip whose
     * start is in the future could never be *ended*, because the end would precede the start, and
     * every arrival would fail. Found by this suite on 2026-09-25.
     */
    @Test
    fun `a trip cannot start in the future, and one that starts can always be ended`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val future = client.post("/v1/trips") {
            auth(ana); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(StartTripRequest.serializer(), StartTripRequest(
                tripId = UUID.randomUUID().toString(), destinationLabel = "The clinic",
                startedAt = clock.instant().plusSeconds(3_600)
            )))
        }
        assertEquals(HttpStatusCode.BadRequest, future.status, future.bodyAsText())

        // And an accepted trip ends cleanly even when the clock has not moved since it started.
        // Started has no edge straight to Completed in the domain's table, so it goes through Active.
        val tripId = UUID.randomUUID().toString()
        assertEquals(HttpStatusCode.Created, client.startTrip(ana, tripId).status)
        assertEquals(HttpStatusCode.OK, client.progress(ana, tripId, TripStates.ACTIVE).status)
        val ended = client.progress(ana, tripId, TripStates.COMPLETED, etaAt = null, source = null, remainingSeconds = 0, fraction = 1f)
        assertEquals(HttpStatusCode.OK, ended.status, ended.bodyAsText())
    }

    @Test
    fun `a retried start is the same trip, not a second one`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val tripId = UUID.randomUUID().toString()
        assertEquals(HttpStatusCode.Created, client.startTrip(ana, tripId, shareWith = listOf(family)).status)
        assertEquals(HttpStatusCode.Created, client.startTrip(ana, tripId, shareWith = listOf(family)).status)
        assertEquals(1, client.trips(ben, family).trips.size, "a retry must not double the trip or its share")
    }

    @Test
    fun `a trip cannot be shared into a circle the traveller does not belong to`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben"); val cy = signIn(client, "cy")
        val theirs = client.family(ben, cy)
        val attempt = client.startTrip(ana, UUID.randomUUID().toString(), shareWith = listOf(theirs))
        assertEquals(HttpStatusCode.Forbidden, attempt.status, attempt.bodyAsText())
        assertTrue(client.trips(cy, theirs).trips.isEmpty())
    }

    @Test
    fun `a member who leaves stops seeing the trips of the circle they left`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val tripId = UUID.randomUUID().toString()
        client.startTrip(ana, tripId, shareWith = listOf(family))
        assertEquals(1, client.trips(ben, family).trips.size)

        val left = client.mutate<Unit>("/v1/circles/$family/leave", ben)
        assertEquals(HttpStatusCode.OK, left.status, left.bodyAsText())
        val after = client.get("/v1/circles/$family/trips") { auth(ben) }
        assertTrue(
            after.status == HttpStatusCode.Forbidden || after.status == HttpStatusCode.NotFound ||
                after.parse(CircleTripsResponse.serializer()).trips.isEmpty(),
            "a former member must not keep seeing the circle's trips: ${after.status}"
        )
    }

    @Test
    fun `an expired share stops showing without anything having to run`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val tripId = UUID.randomUUID().toString()
        // A share that ends in a second: expiry is decided from the clock by the evaluator, so no
        // sweeper has to have run for the view to close.
        val soon = clock.instant().plusSeconds(60)
        assertEquals(HttpStatusCode.Created, client.startTrip(ana, tripId, shareWith = listOf(family), shareUntil = soon).status)
        assertEquals(1, client.trips(ben, family).trips.size)

        // The clock moves, nothing else. No sweeper has run, and none needs to have.
        clock.advance(61)
        assertTrue(client.trips(ben, family).trips.isEmpty(), "an expired share closes the view by itself")
        // And the upkeep pass records it, without that being what closed the view.
        val upkeep = runBlocking { backend.trips.runUpkeep() }
        assertEquals(1, upkeep.expired.size)
    }
}
