package com.cirava.app.core.navigation

import com.cirava.app.domain.location.Coordinate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Locale

class ExternalDirectionsTest {

    private val dera = Coordinate(31.520400, 74.358700)

    @Test
    fun `Google Maps navigation first, then any maps app, then the browser`() {
        val c = ExternalDirections.candidates(dera, "Dera Restaurant")
        assertEquals("google.navigation:q=31.520400,74.358700&mode=d", c[0].uri)
        assertEquals(ExternalDirections.GOOGLE_MAPS, c[0].packageName)
        assertEquals("geo:31.520400,74.358700?q=31.520400,74.358700(Dera%20Restaurant)", c[1].uri)
        assertNull(c[1].packageName)
        assertEquals("https://www.google.com/maps/dir/?api=1&destination=31.520400,74.358700&travelmode=driving", c[2].uri)
        assertNull(c[2].packageName)
    }

    @Test
    fun `a comma-decimal language still sends a decimal point`() {
        val before = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            assertEquals("google.navigation:q=31.520400,74.358700&mode=d", ExternalDirections.candidates(dera, null)[0].uri)
        } finally {
            Locale.setDefault(before)
        }
    }

    @Test
    fun `a label is encoded, and no label adds nothing`() {
        assertEquals("geo:31.520400,74.358700?q=31.520400,74.358700(Ami%27s%20%26%20Co)", ExternalDirections.candidates(dera, "Ami's & Co")[1].uri)
        assertEquals("geo:31.520400,74.358700?q=31.520400,74.358700", ExternalDirections.candidates(dera, "  ")[1].uri)
    }
}
