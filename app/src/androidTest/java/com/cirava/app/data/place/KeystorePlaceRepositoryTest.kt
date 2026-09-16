package com.cirava.app.data.place

import androidx.test.platform.app.InstrumentationRegistry
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.place.Place
import com.cirava.app.domain.place.PlaceId
import com.cirava.app.domain.place.PlaceScope
import com.cirava.app.domain.place.PlaceSource
import com.cirava.app.domain.place.PlaceStorageException
import com.cirava.app.domain.place.PlaceStoreStatus
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.time.Instant

/**
 * Saved places against the real Android Keystore and the real file system. A fresh
 * repository instance per read stands in for process death: if it reads back, the
 * bytes on disk were enough. Tampering is detected, never repaired.
 */
class KeystorePlaceRepositoryTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val file = File(File(context.filesDir, "places"), "places.bin")
    private val me = AccountId("acct_me")
    private val other = AccountId("acct_other")
    private val now = Instant.parse("2026-09-16T12:00:00Z")

    private fun place(id: String, owner: AccountId = me) =
        Place(PlaceId(id), owner, PlaceScope.Private, "Place $id", Coordinate(48.85, 2.29), null, PlaceSource.UserCreated, now, now)

    @Before
    fun clean(): Unit = runBlocking { KeystorePlaceRepository(context).reset() }

    @After
    fun tidy(): Unit = runBlocking { KeystorePlaceRepository(context).reset() }

    @Test
    fun savedPlaces_surviveANewInstance_andAreEncryptedOnDisk(): Unit = runBlocking {
        val first = KeystorePlaceRepository(context)
        first.savePlace(place("home"))
        first.savePlace(place("work"))
        assertEquals(PlaceStoreStatus.Ready, first.status.value)

        val bytes = file.readBytes()
        assertFalse(String(bytes, Charsets.ISO_8859_1).contains("Place home"))

        val second = KeystorePlaceRepository(context)
        val read = second.observePlacesFor(me).first()
        assertEquals(listOf("home", "work"), read.map { it.id.value })
        assertEquals(PlaceStoreStatus.Ready, second.status.value)
    }

    @Test
    fun anotherOwner_seesNothing(): Unit = runBlocking {
        val repo = KeystorePlaceRepository(context)
        repo.savePlace(place("home"))
        assertEquals(emptyList<Place>(), repo.observePlacesFor(other).first())
    }

    @Test
    fun deleteAndOverwrite_persist(): Unit = runBlocking {
        val repo = KeystorePlaceRepository(context)
        repo.savePlace(place("a"))
        repo.savePlace(place("b"))
        repo.deletePlace(PlaceId("a"))
        repo.savePlace(place("b").copy(name = "Renamed"))
        val read = KeystorePlaceRepository(context).observePlacesFor(me).first()
        assertEquals(listOf("Renamed"), read.map { it.name })
        assertFalse(File(file.parentFile, "places.bin.tmp").exists())
    }

    @Test
    fun aTamperedFile_isCorrupt_refusesWrites_andResetRecovers(): Unit = runBlocking {
        KeystorePlaceRepository(context).savePlace(place("home"))
        val bytes = file.readBytes()
        bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 0x01).toByte()
        file.writeBytes(bytes)

        val repo = KeystorePlaceRepository(context)
        assertEquals(emptyList<Place>(), repo.observePlacesFor(me).first())
        assertEquals(PlaceStoreStatus.Corrupt, repo.status.value)
        assertThrows(PlaceStorageException::class.java) { runBlocking { repo.savePlace(place("work")) } }
        // The tampered bytes are left as they were: nothing overwrote the evidence.
        assertTrue(file.readBytes().contentEquals(bytes))

        repo.reset()
        assertEquals(PlaceStoreStatus.Ready, repo.status.value)
        repo.savePlace(place("work"))
        assertEquals(listOf("work"), KeystorePlaceRepository(context).observePlacesFor(me).first().map { it.id.value })
    }

    @Test
    fun aTruncatedFile_isCorrupt(): Unit = runBlocking {
        KeystorePlaceRepository(context).savePlace(place("home"))
        file.writeBytes(file.readBytes().copyOf(5))
        val repo = KeystorePlaceRepository(context)
        repo.observePlacesFor(me).first()
        assertEquals(PlaceStoreStatus.Corrupt, repo.status.value)
    }

    @Test
    fun anEmptyStore_isReadyWithNothing(): Unit = runBlocking {
        val repo = KeystorePlaceRepository(context)
        assertEquals(emptyList<Place>(), repo.observePlacesFor(me).first())
        assertEquals(PlaceStoreStatus.Ready, repo.status.value)
        assertFalse(file.exists())
    }
}
