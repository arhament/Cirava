package com.cirava.app.data.place

import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.place.Place
import com.cirava.app.domain.place.PlaceId
import com.cirava.app.domain.place.PlaceKind
import com.cirava.app.domain.place.PlaceScope
import com.cirava.app.domain.place.PlaceSource
import com.cirava.app.domain.place.search.ProviderPlaceRef
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.time.Instant

/** Every way the bytes can be wrong is a rejection of the whole record, never a partial list. */
class StoredPlacesCodecTest {

    private val now = Instant.parse("2026-09-16T12:00:00.123Z")
    private val me = AccountId("acct_me")

    private fun place(id: String, address: String? = null) =
        Place(PlaceId(id), me, PlaceScope.Private, "Home $id", Coordinate(48.85, 2.29), address, PlaceSource.UserCreated, now, now.plusSeconds(5))

    @Test
    fun `round trip preserves every field including millisecond timestamps and optional address`() {
        val places = listOf(place("a"), place("b", address = "1 Road"))
        assertEquals(places, StoredPlacesCodec.decode(StoredPlacesCodec.encode(places)))
        assertEquals(emptyList<Place>(), StoredPlacesCodec.decode(StoredPlacesCodec.encode(emptyList())))
    }

    @Test
    fun `empty, truncated and trailing bytes are corrupt`() {
        val bytes = StoredPlacesCodec.encode(listOf(place("a")))
        assertThrows(StoredPlacesCorruptException::class.java) { StoredPlacesCodec.decode(ByteArray(0)) }
        assertThrows(StoredPlacesCorruptException::class.java) { StoredPlacesCodec.decode(bytes.copyOf(bytes.size - 3)) }
        assertThrows(StoredPlacesCorruptException::class.java) { StoredPlacesCodec.decode(bytes + byteArrayOf(0)) }
    }

    @Test
    fun `a version byte this codec never wrote is corrupt, not silently migrated`() {
        val bytes = StoredPlacesCodec.encode(listOf(place("a")))
        bytes[0] = (StoredPlacesCodec.VERSION + 1).toByte()
        assertThrows(StoredPlacesCorruptException::class.java) { StoredPlacesCodec.decode(bytes) }
        bytes[0] = 0
        assertThrows(StoredPlacesCorruptException::class.java) { StoredPlacesCodec.decode(bytes) }
    }

    @Test
    fun `kind and provider reference round-trip in the current layout`() {
        val places = listOf(
            place("a").copy(kind = PlaceKind.Home),
            place("b", address = "1 Road").copy(kind = PlaceKind.Custom, source = PlaceSource.GooglePlace, providerRef = ProviderPlaceRef("ChIJabc")),
            place("c").copy(kind = PlaceKind.Work)
        )
        assertEquals(places, StoredPlacesCodec.decode(StoredPlacesCodec.encode(places)))
    }

    /** The Phase 6 layout, byte for byte, as the phone may still hold it: read as custom places with no provider. */
    @Test
    fun `a layout-1 record from Phase 6 is read as custom places with no provider`() {
        val p = place("a", address = "1 Road")
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(1); out.writeInt(1)
            out.writeUTF(p.id.value); out.writeUTF(p.owner.value); out.writeByte(p.scope.ordinal); out.writeUTF(p.name)
            out.writeDouble(p.coordinate.latitude); out.writeDouble(p.coordinate.longitude)
            out.writeBoolean(true); out.writeUTF(p.address!!)
            out.writeByte(p.source.ordinal); out.writeLong(p.createdAt.toEpochMilli()); out.writeLong(p.updatedAt.toEpochMilli())
        }
        val decoded = StoredPlacesCodec.decode(bytes.toByteArray())
        assertEquals(listOf(p), decoded)
        assertEquals(PlaceKind.Custom, decoded.single().kind)
        assertEquals(null, decoded.single().providerRef)
        // Trailing bytes after a layout-1 record are still corrupt: the old layout has no kind byte to absorb them.
        assertThrows(StoredPlacesCorruptException::class.java) { StoredPlacesCodec.decode(bytes.toByteArray() + byteArrayOf(0)) }
    }

    @Test
    fun `an unknown kind ordinal is corrupt`() {
        val bytes = StoredPlacesCodec.encode(listOf(place("a").copy(kind = PlaceKind.Home)))
        // The kind byte precedes the provider flag, which is the last byte of a provider-less record.
        bytes[bytes.size - 2] = 9
        assertThrows(StoredPlacesCorruptException::class.java) { StoredPlacesCodec.decode(bytes) }
    }

    @Test
    fun `an unknown enum ordinal or an impossible count is corrupt`() {
        val bytes = StoredPlacesCodec.encode(listOf(place("a")))
        // Byte layout: version(1) count(4) id(UTF: 2+1) owner(UTF: 2+7) scope(1) ...
        val scopeIndex = 1 + 4 + (2 + 1) + (2 + 7)
        bytes[scopeIndex] = 9
        assertThrows(StoredPlacesCorruptException::class.java) { StoredPlacesCodec.decode(bytes) }

        val negativeCount = StoredPlacesCodec.encode(emptyList()).also { it[1] = 0xFF.toByte() }
        assertThrows(StoredPlacesCorruptException::class.java) { StoredPlacesCodec.decode(negativeCount) }
    }

    @Test
    fun `a domain invariant violation inside the bytes is corrupt`() {
        // Encode a valid list, then flip the latitude sign bits into an out-of-range value.
        val bytes = StoredPlacesCodec.encode(listOf(place("a")))
        val latIndex = 1 + 4 + (2 + 1) + (2 + 7) + 1 + (2 + "Home a".length)
        // 0x7FF0... is +Infinity as a double: rejected by Coordinate.
        bytes[latIndex] = 0x7F; bytes[latIndex + 1] = 0xF0.toByte()
        for (i in 2 until 8) bytes[latIndex + i] = 0
        assertThrows(StoredPlacesCorruptException::class.java) { StoredPlacesCodec.decode(bytes) }
    }

    @Test
    fun `duplicate ids are corrupt`() {
        val bytes = StoredPlacesCodec.encode(listOf(place("a"), place("a")))
        assertThrows(StoredPlacesCorruptException::class.java) { StoredPlacesCodec.decode(bytes) }
    }
}
