package com.cirava.app.domain.navigation

import com.cirava.app.domain.location.Coordinate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The codec against Google's own documented example, a round trip, and every malformed shape. */
class PolylineTest {

    @Test
    fun `decodes the example from Google's polyline documentation`() {
        // "_p~iF~ps|U_ulLnnqC_mqNvxq`@" is the documented sample: (38.5,-120.2) (40.7,-120.95) (43.252,-126.453)
        val points = Polyline.decode(EncodedPolyline("_p~iF~ps|U_ulLnnqC_mqNvxq`@"))
        assertEquals(3, points.size)
        assertEquals(38.5, points[0].latitude, 1e-5)
        assertEquals(-120.2, points[0].longitude, 1e-5)
        assertEquals(40.7, points[1].latitude, 1e-5)
        assertEquals(-120.95, points[1].longitude, 1e-5)
        assertEquals(43.252, points[2].latitude, 1e-5)
        assertEquals(-126.453, points[2].longitude, 1e-5)
    }

    @Test
    fun `round trips at the format's own resolution`() {
        val route = listOf(
            Coordinate(31.5204, 74.3587),
            Coordinate(31.5301, 74.3502),
            Coordinate(31.5497, 74.3436),
            Coordinate(31.5498, 74.3437)
        )
        val decoded = Polyline.decode(Polyline.encode(route))
        assertEquals(route.size, decoded.size)
        route.zip(decoded).forEach { (a, b) ->
            assertEquals(a.latitude, b.latitude, 1e-5)
            assertEquals(a.longitude, b.longitude, 1e-5)
        }
    }

    @Test
    fun `an empty polyline is an empty route, not an error`() {
        assertEquals(emptyList<Coordinate>(), Polyline.decode(EncodedPolyline("")))
        assertEquals("", Polyline.encode(emptyList()).value)
    }

    @Test
    fun `a truncated or malformed polyline is rejected rather than half decoded`() {
        val whole = Polyline.encode(listOf(Coordinate(31.52, 74.35), Coordinate(31.53, 74.36))).value
        // A latitude with no longitude after it.
        assertThrows(Polyline.MalformedPolylineException::class.java) { Polyline.decode(EncodedPolyline(whole.substring(0, 3))) }
        // A value whose continuation bit never terminates.
        assertThrows(Polyline.MalformedPolylineException::class.java) { Polyline.decode(EncodedPolyline("____________")) }
        // A character below the polyline alphabet.
        assertThrows(Polyline.MalformedPolylineException::class.java) { Polyline.decode(EncodedPolyline("_p~iF~ps|U\u0001")) }
    }

    @Test
    fun `a polyline never prints its shape`() {
        val line = Polyline.encode(listOf(Coordinate(31.5204, 74.3587), Coordinate(31.5497, 74.3436)))
        val printed = line.toString()
        assertTrue(printed, printed.contains("chars"))
        assertTrue("the encoded shape must not appear in toString", !printed.contains(line.value))
    }
}
