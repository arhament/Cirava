package com.cirava.app.domain.place

import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.Coordinate
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/**
 * Ownership rules over a deterministic in-memory repository, plus the storage-failure
 * path: a store that refuses is reported, never worked around.
 */
class PlaceServiceTest {

    private val start = Instant.parse("2026-09-16T12:00:00Z")
    private var now = start
    private val clock = object : Clock() {
        override fun instant(): Instant = now
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId?): Clock = this
    }

    private class MemoryRepository : PlaceRepository {
        val store = MutableStateFlow<Map<PlaceId, Place>>(emptyMap())
        var failWrites = false
        override val status: StateFlow<PlaceStoreStatus> = MutableStateFlow(PlaceStoreStatus.Ready)
        override fun observePlacesFor(owner: AccountId): Flow<List<Place>> =
            store.map { m -> m.values.filter { PlaceVisibility.canView(owner, it) }.sortedBy { it.createdAt } }
        override suspend fun getPlace(id: PlaceId): Place? = store.value[id]
        override suspend fun savePlace(place: Place) {
            if (failWrites) throw PlaceStorageException()
            store.value = store.value + (place.id to place)
        }
        override suspend fun deletePlace(id: PlaceId) {
            if (failWrites) throw PlaceStorageException()
            store.value = store.value - id
        }
        override suspend fun reset() { store.value = emptyMap() }
    }

    private val repo = MemoryRepository()
    private val service = PlaceService(repo, clock)
    private val me = AccountId("acct_me")
    private val other = AccountId("acct_other")
    private val home = Coordinate(48.8, 2.3)

    @Test
    fun `create stores a private, user-created place with a trimmed name`() = runTest {
        val place = service.create(me, "  Home ", home).getOrNull()!!
        assertEquals("Home", place.name)
        assertEquals(PlaceScope.Private, place.scope)
        assertEquals(PlaceSource.UserCreated, place.source)
        assertEquals(me, place.owner)
        assertEquals(now, place.createdAt)
        assertEquals(listOf(place), repo.observePlacesFor(me).first())
    }

    @Test
    fun `create refuses an empty or oversized name and a blank address becomes none`() = runTest {
        assertTrue(service.create(me, "   ", home).errorOrNull() is PlaceError.InvalidInput)
        assertTrue(service.create(me, "x".repeat(61), home).errorOrNull() is PlaceError.InvalidInput)
        assertTrue(service.create(me, "Home", home, address = "y".repeat(201)).errorOrNull() is PlaceError.InvalidInput)
        assertNull(service.create(me, "Home", home, address = "  ").getOrNull()!!.address)
    }

    @Test
    fun `another person sees nothing and can change nothing`() = runTest {
        val place = service.create(me, "Home", home).getOrNull()!!
        assertEquals(emptyList<Place>(), repo.observePlacesFor(other).first())
        assertEquals(emptyList<Place>(), service.visibleTo(other, listOf(place)))
        assertEquals(PlaceError.NotOwner, service.rename(other, place.id, "Theirs").errorOrNull())
        assertEquals(PlaceError.NotOwner, service.move(other, place.id, Coordinate(0.0, 0.0)).errorOrNull())
        assertEquals(PlaceError.NotOwner, service.delete(other, place.id).errorOrNull())
        assertEquals("Home", repo.getPlace(place.id)!!.name)
    }

    @Test
    fun `rename and move update the timestamp, move drops a stale address`() = runTest {
        val place = service.create(me, "Home", home, address = "1 Road").getOrNull()!!
        now = start.plusSeconds(60)
        val renamed = service.rename(me, place.id, " Casa ").getOrNull()!!
        assertEquals("Casa", renamed.name)
        assertEquals(now, renamed.updatedAt)
        assertEquals("1 Road", renamed.address)
        now = start.plusSeconds(120)
        val moved = service.move(me, place.id, Coordinate(49.0, 3.0)).getOrNull()!!
        assertEquals(Coordinate(49.0, 3.0), moved.coordinate)
        assertNull(moved.address)
        assertEquals(place.createdAt, moved.createdAt)
    }

    @Test
    fun `rename refuses an invalid name and leaves the place untouched`() = runTest {
        val place = service.create(me, "Home", home).getOrNull()!!
        assertTrue(service.rename(me, place.id, " ").errorOrNull() is PlaceError.InvalidInput)
        assertEquals("Home", repo.getPlace(place.id)!!.name)
    }

    @Test
    fun `delete removes it and a missing place is reported`() = runTest {
        val place = service.create(me, "Home", home).getOrNull()!!
        assertTrue(service.delete(me, place.id).isOk)
        assertNull(repo.getPlace(place.id))
        assertEquals(PlaceError.NotFound, service.delete(me, place.id).errorOrNull())
        assertEquals(PlaceError.NotFound, service.rename(me, PlaceId("nope"), "X").errorOrNull())
    }

    @Test
    fun `a refusing store is reported as unavailable, never swallowed`() = runTest {
        val place = service.create(me, "Home", home).getOrNull()!!
        repo.failWrites = true
        assertEquals(PlaceError.StorageUnavailable, service.create(me, "Work", home).errorOrNull())
        assertEquals(PlaceError.StorageUnavailable, service.rename(me, place.id, "X").errorOrNull())
        assertEquals(PlaceError.StorageUnavailable, service.delete(me, place.id).errorOrNull())
        assertEquals("Home", repo.getPlace(place.id)!!.name)
    }

    @Test
    fun `one home, school and work per owner while custom places are unlimited`() = runTest {
        val first = service.create(me, "Home", home, kind = PlaceKind.Home).getOrNull()!!
        val refused = service.create(me, "Flat", home, kind = PlaceKind.Home).errorOrNull()
        assertEquals(PlaceError.KindTaken(PlaceKind.Home, first), refused)
        assertTrue(service.create(me, "Cafe", home).isOk)
        assertTrue(service.create(me, "Gym", home).isOk)
        // Another owner's home is not this owner's.
        assertTrue(service.create(other, "Home", home, kind = PlaceKind.Home).isOk)
        assertEquals(1, repo.observePlacesFor(me).first().count { it.kind == PlaceKind.Home })
    }

    @Test
    fun `setKind moves the singular kind between places and refuses while another holds it`() = runTest {
        val a = service.create(me, "A", home, kind = PlaceKind.Work).getOrNull()!!
        val b = service.create(me, "B", home).getOrNull()!!
        assertEquals(PlaceError.KindTaken(PlaceKind.Work, a), service.setKind(me, b.id, PlaceKind.Work).errorOrNull())
        assertTrue(service.setKind(me, a.id, PlaceKind.Custom).isOk)
        assertTrue(service.setKind(me, b.id, PlaceKind.Work).isOk)
        assertEquals(PlaceKind.Work, repo.getPlace(b.id)!!.kind)
        // Re-affirming a place's own singular kind is not a conflict with itself.
        assertTrue(service.setKind(me, b.id, PlaceKind.Work).isOk)
        assertEquals(PlaceError.NotOwner, service.setKind(other, b.id, PlaceKind.Custom).errorOrNull())
    }

    @Test
    fun `a provider-sourced place keeps only the confirmed name, coordinate, address and the provider reference`() = runTest {
        val ref = com.cirava.app.domain.place.search.ProviderPlaceRef("ChIJ123")
        val place = service.create(me, "  Lycée  ", home, address = " 2 Rue ", kind = PlaceKind.School, providerRef = ref).getOrNull()!!
        assertEquals(PlaceSource.GooglePlace, place.source)
        assertEquals(ref, place.providerRef)
        assertEquals("Lycée", place.name)
        assertEquals("2 Rue", place.address)
        assertEquals(PlaceKind.School, place.kind)
    }
}
