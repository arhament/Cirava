package com.cirava.app.data.place.address

import com.cirava.app.domain.location.Coordinate
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Addresses for people not at a saved place (2026-11-29): a street only for a precise position, never for an
 * approximate one; one lookup per place, remembered, including a place the phone cannot name.
 */
class AddressesTest {
    private val g62 = AddressParts(street = "Street 31", area = "G-6/2", city = "Islamabad")

    @Test
    fun `a precise position says street and area, an approximate one only the area`() {
        assertEquals("Street 31, G-6/2", describe(g62, approximate = false))
        assertEquals("G-6/2", describe(g62, approximate = true))
    }

    @Test
    fun `missing parts fall back, an unnamed road is not a street, nothing known is nothing`() {
        assertEquals("Islamabad", describe(AddressParts(null, null, "Islamabad"), approximate = true))
        assertEquals("Islamabad", describe(AddressParts("Unnamed Road", null, "Islamabad"), approximate = false))
        assertEquals("Street 31, Islamabad", describe(AddressParts("Street 31", " ", "Islamabad"), approximate = false))
        assertNull(describe(AddressParts(null, null, null), approximate = false))
    }

    private class Counting(private val answer: AddressParts?) : AddressResolver {
        val asked = mutableListOf<Coordinate>()
        override suspend fun lookUp(coordinate: Coordinate): AddressParts? { asked += coordinate; return answer }
    }

    @Test
    fun `a person who is not moving costs one lookup, a few metres of drift too`() = runTest {
        val r = Counting(g62)
        val book = AddressBook(r)
        val here = Coordinate(33.70000, 73.05000)
        repeat(5) { assertEquals("Street 31, G-6/2", book.describe(here, approximate = false)) }
        assertEquals("Street 31, G-6/2", book.describe(Coordinate(33.70002, 73.05001), approximate = false)) // ~2 m away
        assertEquals(1, r.asked.size)
        // An approximate position is keyed by about 1 km, and asks separately (it says less).
        assertEquals("G-6/2", book.describe(Coordinate(33.701, 73.051), approximate = true))
        assertEquals(2, r.asked.size)
    }

    @Test
    fun `a place the phone cannot name is remembered as such and not asked again`() = runTest {
        val r = Counting(null)
        val book = AddressBook(r)
        repeat(3) { assertNull(book.describe(Coordinate(1.0, 2.0), approximate = false)) }
        assertEquals(1, r.asked.size)
    }

    @Test
    fun `the book keeps at most its capacity, oldest first out`() = runTest {
        val r = Counting(g62)
        val book = AddressBook(r, capacity = 2)
        book.describe(Coordinate(1.0, 1.0), false); book.describe(Coordinate(2.0, 2.0), false); book.describe(Coordinate(3.0, 3.0), false)
        book.describe(Coordinate(1.0, 1.0), false) // dropped, so asked again
        assertEquals(4, r.asked.size)
    }
}
