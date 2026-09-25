package com.cirava.backend.routing

import com.cirava.backend.Backend
import com.cirava.backend.notifications.LocalSinkEmailProvider
import com.cirava.backend.testing.IdentityClient
import com.cirava.backend.testing.IdentityClient.auth
import com.cirava.backend.testing.TestInfra
import com.cirava.contract.v1.PlanRouteRequest
import com.cirava.contract.v1.PlanRouteResponse
import com.cirava.contract.v1.RoutePointDto
import com.cirava.contract.v1.RouteReasons
import com.cirava.contract.v1.SessionGrant
import io.ktor.client.HttpClient
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

/**
 * Route planning over Cirava's API (docs/adr/0043): authenticated, validated before a
 * provider is ever asked, answered from cache when the same question was already bought,
 * and honest about every way the provider can fail.
 *
 * The provider is a recording double, so these tests spend no quota; `RoutesLiveTest`
 * is the one that calls Google for real. One backend serves the class — a backend per
 * test would be a connection pool and a Ktor app per test.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RouteFlowTest {

    private val json = IdentityClient.json
    private val lahore = RoutePointDto(31.5204, 74.3587)
    private val nearby = RoutePointDto(31.5497, 74.3436)

    /** One double whose answer each test sets, and which counts what it was asked. */
    private class Switchable : RoutesProvider {
        @Volatile var answer: RoutingOutcome = RoutingOutcome.Err(RoutingError.Unavailable)
        val calls = AtomicInteger()
        @Volatile var lastMode: String? = null
        override suspend fun compute(
            originLat: Double, originLon: Double, destinationLat: Double, destinationLon: Double,
            mode: String, alternatives: Boolean, avoidTolls: Boolean, avoidHighways: Boolean
        ): RoutingOutcome {
            calls.incrementAndGet()
            lastMode = mode
            return answer
        }
        fun reset(next: RoutingOutcome) { answer = next; calls.set(0); lastMode = null }
    }

    private val provider = Switchable()
    private val sink = LocalSinkEmailProvider()
    private val backend: Backend = TestInfra.backend(email = sink, routesProvider = provider)

    @BeforeEach
    fun clean() {
        runBlocking { TestInfra.clear(backend.db) }
        TestInfra.clearRedis()
        sink.clear()
        provider.reset(twoRoutes())
    }

    @AfterAll
    fun close() = backend.close()

    private fun twoRoutes() = RoutingOutcome.Ok(
        listOf(
            ProviderRoute(6948, Duration.ofSeconds(965), "qik_E_ezdM`@M", "Best route"),
            ProviderRoute(7400, Duration.ofSeconds(1020), "qik_E_ezdMxyz", "Alternative")
        )
    )

    private fun request(alternatives: Boolean = true) = PlanRouteRequest(
        origin = lahore, destination = nearby, destinationLabel = "Office", alternatives = alternatives
    )

    private suspend fun signIn(client: HttpClient, name: String): SessionGrant =
        IdentityClient.signIn(client, sink, "$name@example.com", IdentityClient.device("device-route-$name-1", name)).session

    private suspend fun HttpClient.plan(grant: SessionGrant, body: PlanRouteRequest): HttpResponse =
        post("/v1/routes:plan") {
            auth(grant)
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(PlanRouteRequest.serializer(), body))
        }

    @Test
    fun `a route is planned once and the same question is answered from cache`() = TestInfra.app(backend) {
        val grant = signIn(client, "cache")
        val first = client.plan(grant, request())
        assertEquals(200, first.status.value, first.bodyAsText())
        val planned = json.decodeFromString(PlanRouteResponse.serializer(), first.bodyAsText())
        assertEquals(6948, planned.primary.distanceMeters)
        assertEquals(965, planned.primary.durationSeconds)
        assertEquals("Best route", planned.primary.label)
        assertEquals(1, planned.alternatives.size)
        assertFalse(planned.cached)
        assertEquals(1, provider.calls.get())

        val second = client.plan(grant, request())
        val cached = json.decodeFromString(PlanRouteResponse.serializer(), second.bodyAsText())
        assertTrue(cached.cached, "the second identical request must come from cache")
        assertEquals(1, provider.calls.get(), "an identical question must not be bought twice")
        assertEquals(planned.primary.encodedPolyline, cached.primary.encodedPolyline)

        // A different question is a different purchase.
        client.plan(grant, request().copy(mode = "Walk"))
        assertEquals(2, provider.calls.get())
        assertEquals("Walk", provider.lastMode)
    }

    @Test
    fun `a nudged origin reuses the answer rather than paying again`() = TestInfra.app(backend) {
        val grant = signIn(client, "nudge")
        client.plan(grant, request())
        client.plan(grant, request().copy(origin = RoutePointDto(lahore.latitude + 0.00002, lahore.longitude)))
        assertEquals(1, provider.calls.get(), "a couple of metres is not a new route")
    }

    @Test
    fun `planning requires a session`() = TestInfra.app(backend) {
        val response = client.post("/v1/routes:plan") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(PlanRouteRequest.serializer(), request()))
        }
        assertEquals(401, response.status.value)
        assertEquals(0, provider.calls.get())
    }

    @Test
    fun `nonsense is refused before a provider is ever asked`() = TestInfra.app(backend) {
        val grant = signIn(client, "invalid")
        assertEquals(400, client.plan(grant, request().copy(mode = "Teleport")).status.value)
        assertEquals(400, client.plan(grant, request().copy(destinationLabel = "")).status.value)
        assertEquals(400, client.plan(grant, request().copy(origin = RoutePointDto(91.0, 0.0))).status.value)
        assertEquals(400, client.plan(grant, request().copy(destination = RoutePointDto(0.0, 181.0))).status.value)
        // Half the planet away, and standing on the spot.
        assertEquals(400, client.plan(grant, request().copy(destination = RoutePointDto(-33.87, 151.21))).status.value)
        assertEquals(400, client.plan(grant, request().copy(destination = lahore)).status.value)
        assertEquals(0, provider.calls.get(), "no invalid request may reach the provider")
    }

    @Test
    fun `every provider failure becomes an honest answer with a reason`() = TestInfra.app(backend) {
        val grant = signIn(client, "errors")
        listOf(
            Triple(RoutingError.NoRouteFound, 404, RouteReasons.NO_ROUTE_FOUND),
            Triple(RoutingError.DestinationUnreachable, 400, RouteReasons.DESTINATION_UNREACHABLE),
            Triple(RoutingError.QuotaExceeded, 429, RouteReasons.QUOTA_EXCEEDED),
            Triple(RoutingError.NotConfigured, 503, RouteReasons.ROUTING_NOT_CONFIGURED),
            Triple(RoutingError.Unavailable, 503, RouteReasons.ROUTING_UNAVAILABLE)
        ).forEachIndexed { index, (error, status, reason) ->
            provider.reset(RoutingOutcome.Err(error))
            TestInfra.clearRedis()
            // A distinct destination per case, so no case is answered from another's cache.
            val body = request().copy(destination = RoutePointDto(nearby.latitude + index * 0.01, nearby.longitude))
            val response = client.plan(grant, body)
            val text = response.bodyAsText()
            assertEquals(status, response.status.value, "$error -> $text")
            assertTrue(text.contains(reason), "$error: $text")
        }
    }

    @Test
    fun `a deployment with no routing key says so instead of pretending`() = TestInfra.app(backend) {
        provider.reset(RoutingOutcome.Err(RoutingError.NotConfigured))
        val grant = signIn(client, "unconfigured")
        val response = client.plan(grant, request())
        assertEquals(503, response.status.value)
        assertTrue(response.bodyAsText().contains(RouteReasons.ROUTING_NOT_CONFIGURED))
        // And the binding a keyless deployment actually gets refuses without asking anyone.
        val outcome = runBlocking {
            UnconfiguredRoutesProvider.compute(0.0, 0.0, 1.0, 1.0, "Drive", false, false, false)
        }
        assertEquals(RoutingOutcome.Err(RoutingError.NotConfigured), outcome)
    }

    @Test
    fun `the cache key is a hash, so Redis holds no coordinate`() {
        val key = RouteService(UnconfiguredRoutesProvider, backend.redis, backend.clock).cacheKey(request())
        assertTrue(key.startsWith("route:"))
        assertFalse(key.contains("31.5"), "a coordinate must not appear in the key")
        assertFalse(key.contains("74.3"))
        assertEquals("route:".length + 32, key.length)
    }

    @Test
    fun `the field mask asks for exactly what Cirava renders`() {
        assertEquals(
            "routes.duration,routes.distanceMeters,routes.polyline.encodedPolyline,routes.routeLabels",
            GoogleRoutesProvider.FIELD_MASK
        )
        assertEquals("WALK", GoogleRoutesProvider.travelMode("Walk"))
        assertEquals("BICYCLE", GoogleRoutesProvider.travelMode("Cycle"))
        assertEquals("DRIVE", GoogleRoutesProvider.travelMode("Drive"))
        assertEquals("Best route", GoogleRoutesProvider.readableLabel("DEFAULT_ROUTE"))
        assertEquals(null, GoogleRoutesProvider.readableLabel("SOMETHING_NEW"))
        assertEquals(RoutingError.QuotaExceeded, GoogleRoutesProvider.classify(429))
        assertEquals(RoutingError.NotConfigured, GoogleRoutesProvider.classify(403))
        assertEquals(RoutingError.DestinationUnreachable, GoogleRoutesProvider.classify(400))
        assertEquals(RoutingError.Unavailable, GoogleRoutesProvider.classify(500))
    }
}
