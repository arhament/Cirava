package com.cirava.app.domain.navigation

import com.cirava.app.domain.location.Coordinate

/**
 * A route's shape as the provider encodes it (Google's polyline algorithm: zig-zag
 * varint over 1e5-scaled deltas). Kept encoded because that is the compact form a route
 * is transported and cached in; decoded only where geometry is actually needed — drawing
 * the line and measuring progress along it.
 *
 * [toString] never prints the shape: a polyline is a full trace of where someone is
 * going, which is exactly what the privacy rules keep out of logs (docs/adr/0043).
 */
@JvmInline
value class EncodedPolyline(val value: String) {
    override fun toString(): String = "EncodedPolyline(${value.length} chars)"
}

/**
 * The encoded-polyline codec, pure so route geometry can be tested without a provider.
 * Decoding rejects a truncated or malformed string rather than returning a plausible
 * half-route: a wrong shape would silently corrupt progress and arrival.
 */
object Polyline {

    class MalformedPolylineException(message: String) : IllegalArgumentException(message)

    private const val SCALE = 1e5

    /** Decodes to coordinates in order. Throws [MalformedPolylineException] for anything that is not a whole polyline. */
    fun decode(encoded: EncodedPolyline): List<Coordinate> {
        val text = encoded.value
        if (text.isEmpty()) return emptyList()
        val points = ArrayList<Coordinate>(text.length / 4 + 1)
        var index = 0
        var lat = 0
        var lon = 0
        while (index < text.length) {
            lat += nextDelta(text, index).also { index = it.nextIndex }.value
            if (index >= text.length) throw MalformedPolylineException("latitude without a longitude at $index")
            lon += nextDelta(text, index).also { index = it.nextIndex }.value
            val latitude = lat / SCALE
            val longitude = lon / SCALE
            if (latitude < -90.0 || latitude > 90.0 || longitude < -180.0 || longitude > 180.0) {
                throw MalformedPolylineException("decoded a point outside the world at $index")
            }
            points += Coordinate(latitude, longitude)
        }
        return points
    }

    /** Encodes coordinates. Round-trips with [decode] to 1e-5 degrees, which is the format's own resolution. */
    fun encode(points: List<Coordinate>): EncodedPolyline {
        val out = StringBuilder()
        var lastLat = 0
        var lastLon = 0
        points.forEach { point ->
            val lat = Math.round(point.latitude * SCALE).toInt()
            val lon = Math.round(point.longitude * SCALE).toInt()
            writeDelta(out, lat - lastLat)
            writeDelta(out, lon - lastLon)
            lastLat = lat
            lastLon = lon
        }
        return EncodedPolyline(out.toString())
    }

    private class Delta(val value: Int, val nextIndex: Int)

    private fun nextDelta(text: String, from: Int): Delta {
        var index = from
        var shift = 0
        var result = 0
        while (true) {
            if (index >= text.length) throw MalformedPolylineException("polyline ends mid-value at $index")
            val byte = text[index].code - 63
            if (byte < 0 || byte > 63) throw MalformedPolylineException("character outside the polyline alphabet at $index")
            index++
            result = result or ((byte and 0x1f) shl shift)
            if (byte < 0x20) break
            shift += 5
            if (shift > 30) throw MalformedPolylineException("value too long to be a coordinate delta at $index")
        }
        val zigzag = if (result and 1 != 0) (result shr 1).inv() else result shr 1
        return Delta(zigzag, index)
    }

    private fun writeDelta(out: StringBuilder, delta: Int) {
        var value = if (delta < 0) (delta shl 1).inv() else delta shl 1
        while (value >= 0x20) {
            out.append(((0x20 or (value and 0x1f)) + 63).toChar())
            value = value shr 5
        }
        out.append((value + 63).toChar())
    }
}
