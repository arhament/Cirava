package com.cirava.app.data.place

import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.place.Place
import com.cirava.app.domain.place.PlaceId
import com.cirava.app.domain.place.PlaceKind
import com.cirava.app.domain.place.PlaceScope
import com.cirava.app.domain.place.PlaceSource
import com.cirava.app.domain.place.search.ProviderPlaceRef
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.UTFDataFormatException
import java.time.DateTimeException
import java.time.Instant

/** Thrown for any byte sequence that is not exactly a valid record. The caller fails closed. */
class StoredPlacesCorruptException(cause: Throwable? = null) : Exception("Stored places failed decoding", cause)

/**
 * Plaintext serialisation of the whole place list, applied *before* encryption.
 *
 * Hand-rolled and versioned, like `StoredSessionCodec`: a small, stable layout whose
 * every failure is reported as [StoredPlacesCorruptException]. A version byte this
 * codec never wrote, an unknown enum ordinal, a domain invariant violation, or trailing
 * bytes all reject the whole record — a half-read place list is worse than none.
 *
 * Layout 2 (Phase 13) adds the kind and the optional provider reference after the
 * timestamps; a layout-1 record (Phase 6) is read as custom places with no provider,
 * which is exactly what they were. Writing is always the current layout.
 */
internal object StoredPlacesCodec {

    const val VERSION: Byte = 2
    private const val VERSION_1: Byte = 1

    fun encode(places: List<Place>): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(VERSION.toInt())
            out.writeInt(places.size)
            places.forEach { p ->
                out.writeUTF(p.id.value)
                out.writeUTF(p.owner.value)
                out.writeByte(p.scope.ordinal)
                out.writeUTF(p.name)
                out.writeDouble(p.coordinate.latitude)
                out.writeDouble(p.coordinate.longitude)
                out.writeBoolean(p.address != null)
                p.address?.let(out::writeUTF)
                out.writeByte(p.source.ordinal)
                out.writeLong(p.createdAt.toEpochMilli())
                out.writeLong(p.updatedAt.toEpochMilli())
                out.writeByte(p.kind.ordinal)
                out.writeBoolean(p.providerRef != null)
                p.providerRef?.let { out.writeUTF(it.value) }
            }
        }
        return bytes.toByteArray()
    }

    fun decode(bytes: ByteArray): List<Place> = try {
        DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            val version = input.readByte()
            if (version != VERSION && version != VERSION_1) throw StoredPlacesCorruptException(IllegalStateException("Unsupported stored places version $version"))
            val count = input.readInt()
            if (count < 0 || count > MAX_PLACES) throw StoredPlacesCorruptException(IllegalStateException("Implausible place count $count"))
            val places = List(count) {
                val id = PlaceId(input.readUTF())
                val owner = AccountId(input.readUTF())
                val scope = PlaceScope.entries.getOrNull(input.readByte().toInt())
                    ?: throw StoredPlacesCorruptException(IllegalStateException("Unknown scope ordinal"))
                val name = input.readUTF()
                val coordinate = Coordinate(input.readDouble(), input.readDouble())
                val address = if (input.readBoolean()) input.readUTF() else null
                val source = PlaceSource.entries.getOrNull(input.readByte().toInt())
                    ?: throw StoredPlacesCorruptException(IllegalStateException("Unknown source ordinal"))
                val createdAt = Instant.ofEpochMilli(input.readLong())
                val updatedAt = Instant.ofEpochMilli(input.readLong())
                val kind = if (version == VERSION_1) PlaceKind.Custom else PlaceKind.entries.getOrNull(input.readByte().toInt())
                    ?: throw StoredPlacesCorruptException(IllegalStateException("Unknown kind ordinal"))
                val providerRef = if (version != VERSION_1 && input.readBoolean()) ProviderPlaceRef(input.readUTF()) else null
                Place(id, owner, scope, name, coordinate, address, source, createdAt, updatedAt, kind, providerRef)
            }
            if (input.read() != -1) throw StoredPlacesCorruptException(IllegalStateException("Trailing bytes"))
            if (places.map { it.id }.toSet().size != places.size) throw StoredPlacesCorruptException(IllegalStateException("Duplicate place id"))
            places
        }
    } catch (e: StoredPlacesCorruptException) {
        throw e
    } catch (e: EOFException) {
        throw StoredPlacesCorruptException(e)
    } catch (e: UTFDataFormatException) {
        throw StoredPlacesCorruptException(e)
    } catch (e: IOException) {
        throw StoredPlacesCorruptException(e)
    } catch (e: IllegalArgumentException) {
        throw StoredPlacesCorruptException(e)
    } catch (e: DateTimeException) {
        // An instant outside the representable range: not a record this codec wrote.
        throw StoredPlacesCorruptException(e)
    }

    /** A sanity bound, not a product limit: a count above it can only be corruption. */
    const val MAX_PLACES = 10_000
}
