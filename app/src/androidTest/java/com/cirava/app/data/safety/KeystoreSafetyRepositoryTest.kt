package com.cirava.app.data.safety

import androidx.test.platform.app.InstrumentationRegistry
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.safety.DeliveryStatus
import com.cirava.app.domain.safety.SafetyAlert
import com.cirava.app.domain.safety.SafetyAlertCause
import com.cirava.app.domain.safety.SafetyAlertId
import com.cirava.app.domain.safety.SafetyAlertResolution
import com.cirava.app.domain.safety.SafetyAlertState
import com.cirava.app.domain.safety.SafetyRetentionPolicy
import com.cirava.app.domain.safety.SafetySession
import com.cirava.app.domain.safety.SafetySessionId
import com.cirava.app.domain.safety.SafetySessionKind
import com.cirava.app.domain.safety.SafetySessionState
import com.cirava.app.domain.safety.SafetyStorageException
import com.cirava.app.domain.safety.SafetyStoreStatus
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
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

/**
 * Safety records against the real Android Keystore and file system. A fresh instance
 * per read stands in for process death — which is exactly the case a check-in must
 * survive for its deadline to be found later. Tampering is detected, never repaired.
 */
class KeystoreSafetyRepositoryTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val file = File(File(context.filesDir, "safety"), "safety.bin")
    private val me = AccountId("acct_me")
    private val sara = AccountId("acct_sara")
    private val circle = CircleId("c1")
    private val now = Instant.parse("2026-09-16T12:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)

    private fun repo(retention: SafetyRetentionPolicy = SafetyRetentionPolicy.InitialDefaults) =
        KeystoreSafetyRepository(context, clock, retention)

    private fun session(id: String, note: String? = "Back by ten") =
        SafetySession(SafetySessionId(id), me, circle, SafetySessionKind.Journey("the station"), note, now, now.plusSeconds(3600))

    @Before
    fun clean(): Unit = runBlocking { repo().reset() }

    @After
    fun tidy(): Unit = runBlocking { repo().reset() }

    @Test
    fun records_surviveANewInstance_andNothingReadableIsOnDisk(): Unit = runBlocking {
        val first = repo()
        first.saveSession(session("s1"))
        first.saveAlert(SafetyAlert(SafetyAlertId("a1"), me, circle, SafetyAlertCause.HelpRequested, now, deliveries = mapOf(sara to DeliveryStatus.AwaitingRemoteCapability)))
        assertEquals(SafetyStoreStatus.Ready, first.status.value)

        val raw = String(file.readBytes(), Charsets.ISO_8859_1)
        assertFalse(raw.contains("Back by ten"))
        assertFalse(raw.contains("the station"))
        assertFalse(raw.contains("acct_"))

        val second = repo()
        assertEquals(listOf("s1"), second.observeSessions().first().map { it.id.value })
        assertEquals("Back by ten", second.getSession(SafetySessionId("s1"))!!.note)
        assertEquals(listOf("a1"), second.observeAlerts().first().map { it.id.value })
        assertEquals(SafetyStoreStatus.Ready, second.status.value)
        assertFalse(File(file.parentFile, "safety.bin.tmp").exists())
    }

    @Test
    fun emptyStore_isReadyAndEmpty(): Unit = runBlocking {
        val r = repo()
        assertTrue(r.getSessions().isEmpty())
        assertTrue(r.getAlerts().isEmpty())
        assertEquals(SafetyStoreStatus.Ready, r.status.value)
        assertFalse(file.exists())
    }

    @Test
    fun overwrite_persistsTheLatestState(): Unit = runBlocking {
        val r = repo()
        val s = session("s1")
        r.saveSession(s)
        r.saveSession(s.copy(state = SafetySessionState.Completed, endedAt = now.plusSeconds(10)))
        val read = repo().getSession(s.id)!!
        assertEquals(SafetySessionState.Completed, read.state)
        assertEquals(1, repo().getSessions().size)
    }

    @Test
    fun aTamperedFile_isCorrupt_refusesWrites_andResetRecovers(): Unit = runBlocking {
        repo().saveSession(session("s1"))
        val bytes = file.readBytes()
        bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 0x01).toByte()
        file.writeBytes(bytes)

        val r = repo()
        assertTrue(r.getSessions().isEmpty())
        assertEquals(SafetyStoreStatus.Corrupt, r.status.value)
        assertThrows(SafetyStorageException::class.java) { runBlocking { r.saveSession(session("s2")) } }
        assertTrue(file.readBytes().contentEquals(bytes))

        r.reset()
        assertEquals(SafetyStoreStatus.Ready, r.status.value)
        r.saveSession(session("s2"))
        assertEquals(listOf("s2"), repo().getSessions().map { it.id.value })
    }

    @Test
    fun aSessionAndItsAlert_landInOneWrite_orNotAtAll(): Unit = runBlocking {
        val r = repo()
        val missed = session("s1").copy(state = SafetySessionState.Missed, endedAt = now.plusSeconds(3600), missedObservedAt = now.plusSeconds(3700))
        val alert = SafetyAlert(SafetyAlertId("a1"), me, circle, SafetyAlertCause.MissedCheckIn(missed.id), now.plusSeconds(3700), deliveries = mapOf(sara to DeliveryStatus.AwaitingRemoteCapability))
        r.saveSessionAndAlert(missed, alert)
        val reread = repo()
        assertEquals(SafetySessionState.Missed, reread.getSession(missed.id)!!.state)
        assertEquals(listOf("a1"), reread.getAlerts().map { it.id.value })

        // Tampered: the pair is refused together, and the file is left as evidence.
        val bytes = file.readBytes()
        bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 0x01).toByte()
        file.writeBytes(bytes)
        val corrupt = repo()
        assertThrows(SafetyStorageException::class.java) { runBlocking { corrupt.saveSessionAndAlert(session("s2"), alert.copy(id = SafetyAlertId("a2"))) } }
        assertTrue(corrupt.getSessions().isEmpty() && corrupt.getAlerts().isEmpty())
        assertTrue(file.readBytes().contentEquals(bytes))
    }

    @Test
    fun retention_isAppliedOnWriteAndOnLoad(): Unit = runBlocking {
        val short = SafetyRetentionPolicy(keepEndedFor = Duration.ofDays(1), maxRecords = 50)
        val r = repo(short)
        val old = now.minus(Duration.ofDays(3))
        r.saveSession(SafetySession(SafetySessionId("old"), me, circle, SafetySessionKind.CheckIn, null, old.minusSeconds(60), old, SafetySessionState.Completed, old))
        r.saveSession(session("live"))
        r.saveAlert(SafetyAlert(SafetyAlertId("gone"), me, circle, SafetyAlertCause.HelpRequested, old, SafetyAlertState.Resolved, emptyList(), old, SafetyAlertResolution.Withdrawn))
        assertEquals(listOf("live"), r.getSessions().map { it.id.value })
        assertTrue(r.getAlerts().isEmpty())
        assertEquals(listOf("live"), repo(short).getSessions().map { it.id.value })
    }
}
