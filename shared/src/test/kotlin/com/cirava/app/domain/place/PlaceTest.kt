package com.cirava.app.domain.place

import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.Coordinate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class PlaceTest {

    private val now = Instant.parse("2026-09-16T12:00:00Z")
    private val me = AccountId("acct_me")
    private val other = AccountId("acct_other")

    private fun place(name: String = "Home", address: String? = null, owner: AccountId = me, updatedAt: Instant = now) =
        Place(PlaceId("p1"), owner, PlaceScope.Private, name, Coordinate(48.8, 2.3), address, PlaceSource.UserCreated, now, updatedAt)

    @Test
    fun `a name must be present, trimmed and bounded`() {
        assertThrows(IllegalArgumentException::class.java) { place(name = "") }
        assertThrows(IllegalArgumentException::class.java) { place(name = "   ") }
        assertThrows(IllegalArgumentException::class.java) { place(name = " Home") }
        assertThrows(IllegalArgumentException::class.java) { place(name = "x".repeat(Place.MAX_NAME_LENGTH + 1)) }
        place(name = "x".repeat(Place.MAX_NAME_LENGTH))
        assertTrue(Place.isValidName("  Home  "))
        assertFalse(Place.isValidName("  "))
    }

    @Test
    fun `an address is optional but never blank or oversized`() {
        assertThrows(IllegalArgumentException::class.java) { place(address = " ") }
        assertThrows(IllegalArgumentException::class.java) { place(address = "y".repeat(Place.MAX_ADDRESS_LENGTH + 1)) }
        assertEquals("1 Road", place(address = "1 Road").address)
    }

    @Test
    fun `updatedAt cannot precede createdAt`() {
        assertThrows(IllegalArgumentException::class.java) { place(updatedAt = now.minusSeconds(1)) }
    }

    @Test
    fun `a place never prints its coordinate`() {
        val printed = place().toString()
        assertFalse(printed.contains("48.8"))
        assertFalse(printed.contains("2.3"))
    }

    @Test
    fun `a private place is visible to its owner and to nobody else`() {
        assertTrue(PlaceVisibility.canView(me, place()))
        assertFalse(PlaceVisibility.canView(other, place()))
        assertFalse(PlaceVisibility.canView(other, place(owner = me)))
    }

    @Test
    fun `only the owner edits`() {
        assertTrue(PlaceVisibility.canEdit(me, place()))
        assertFalse(PlaceVisibility.canEdit(other, place()))
    }

    @Test
    fun `only scopes and sources with a producer exist in this phase`() {
        // Circle scope still has no consent path; the Google source arrived with the Places adapter (Phase 13).
        assertEquals(listOf(PlaceScope.Private), PlaceScope.entries)
        assertEquals(listOf(PlaceSource.UserCreated, PlaceSource.GooglePlace), PlaceSource.entries)
    }

    @Test
    fun `a provider reference exists exactly for a provider-sourced place`() {
        val ref = com.cirava.app.domain.place.search.ProviderPlaceRef("ChIJ-example")
        assertThrows(IllegalArgumentException::class.java) { place().copy(source = PlaceSource.GooglePlace) }
        assertThrows(IllegalArgumentException::class.java) { place().copy(providerRef = ref) }
        assertEquals(ref, place().copy(source = PlaceSource.GooglePlace, providerRef = ref).providerRef)
    }

    @Test
    fun `home, school and work are singular per owner and custom places are not`() {
        val home = place().copy(id = PlaceId("h"), kind = PlaceKind.Home)
        val cafe = place(name = "Cafe").copy(id = PlaceId("c1"), kind = PlaceKind.Custom)
        val owned = listOf(home, cafe)
        assertEquals(home, PlaceRules.holderOf(PlaceKind.Home, owned))
        assertEquals(null, PlaceRules.holderOf(PlaceKind.Home, owned, excluding = PlaceId("h")))
        assertEquals(null, PlaceRules.holderOf(PlaceKind.School, owned))
        assertEquals(null, PlaceRules.holderOf(PlaceKind.Custom, owned))
        assertTrue(PlaceKind.Home.isSingular && PlaceKind.School.isSingular && PlaceKind.Work.isSingular)
        assertFalse(PlaceKind.Custom.isSingular)
    }

    @Test
    fun `a place defaults to a custom kind with no provider`() {
        assertEquals(PlaceKind.Custom, place().kind)
        assertEquals(null, place().providerRef)
    }
}
