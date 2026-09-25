package com.cirava.backend.routing

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/**
 * **Live integration test — tagged `live`, excluded from `:backend:test`.** It spends
 * real Routes API quota: one `computeRoutes` call per run. Run it with
 * `./gradlew :backend:routesLive` after exporting `CIRAVA_ROUTES_API_KEY`
 * (see `infra/local/local.env`); it skips itself when the key is absent.
 *
 * It proves the leg no double can: the field mask Cirava sends is accepted by Google,
 * the response parses into `ProviderRoute`, and the polyline decodes to a real shape.
 * Nothing is printed but counts and magnitudes — no coordinate, no polyline, no key.
 */
@Tag("live")
class RoutesLiveTest {

    private val apiKey: String? = System.getenv("CIRAVA_ROUTES_API_KEY")?.takeIf { it.isNotBlank() }

    @Test
    fun `a real route comes back under Cirava's field mask and decodes to a shape`() = runBlocking {
        assumeTrue(apiKey != null, "live routing needs CIRAVA_ROUTES_API_KEY")
        val http = HttpClient(OkHttp) {
            install(HttpTimeout) { connectTimeoutMillis = 5_000; requestTimeoutMillis = 15_000; socketTimeoutMillis = 15_000 }
            expectSuccess = false
        }
        try {
            val provider = GoogleRoutesProvider(apiKey!!, http)
            // Two points a few kilometres apart in Lahore, where the device gate runs.
            val outcome = provider.compute(
                originLat = 31.5204, originLon = 74.3587,
                destinationLat = 31.5497, destinationLon = 74.3436,
                mode = "Drive", alternatives = true, avoidTolls = false, avoidHighways = false
            )
            assertTrue(outcome is RoutingOutcome.Ok, "Google refused the request: $outcome")
            val routes = (outcome as RoutingOutcome.Ok).routes
            assertTrue(routes.isNotEmpty(), "a route must come back between two points in one city")

            val primary = routes.first()
            assertTrue(primary.distanceMeters in 1_000..60_000, "implausible distance ${primary.distanceMeters} m")
            assertTrue(primary.duration.seconds in 60..7_200, "implausible duration ${primary.duration}")
            assertTrue(primary.encodedPolyline.isNotBlank(), "a route must carry a shape to draw")

            // The shape must be a real polyline: Cirava's own decoder is what will draw it.
            val shape = com.cirava.app.domain.navigation.Polyline.decode(
                com.cirava.app.domain.navigation.EncodedPolyline(primary.encodedPolyline)
            )
            assertTrue(shape.size >= 2, "a drawable route needs at least two points, got ${shape.size}")
            assertTrue(shape.all { it.latitude in 31.0..32.0 && it.longitude in 74.0..75.0 }, "the shape must lie in the city it routes across")
            println(
                "CIRAVA-LIVE routes n=" + routes.size +
                    " distance=" + primary.distanceMeters + "m" +
                    " duration=" + primary.duration.seconds + "s" +
                    " points=" + shape.size +
                    " label=" + (primary.label ?: "-")
            )
        } finally {
            http.close()
        }
    }
}
