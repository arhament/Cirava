package com.cirava.app.data.driving

import androidx.test.platform.app.InstrumentationRegistry
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.driving.DrivingGrantId
import com.cirava.app.domain.driving.DrivingPreferences
import com.cirava.app.domain.driving.DrivingRetentionPolicy
import com.cirava.app.domain.driving.DrivingSession
import com.cirava.app.domain.driving.DrivingSessionId
import com.cirava.app.domain.driving.DrivingSessionState
import com.cirava.app.domain.driving.DrivingShareGrant
import com.cirava.app.domain.driving.DrivingStartMode
import com.cirava.app.domain.driving.DrivingStorageException
import com.cirava.app.domain.driving.DrivingStoreStatus
import com.cirava.app.domain.driving.EvidenceSummary
import com.cirava.app.domain.driving.InteractionSummary
import com.cirava.app.domain.driving.MovementLevel
import com.cirava.app.domain.identity.AccountId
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

/** The driving record against the real Keystore and file system: survives a new instance, fails closed, keeps only a summary. */
class KeystoreDrivingRepositoryTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val file = File(File(context.filesDir, "driving"), "driving.bin")
    private val me = AccountId("acct_me")
    private val now = Instant.parse("2026-09-17T12:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)

    private fun repo(retention: DrivingRetentionPolicy = DrivingRetentionPolicy.InitialDefaults) = KeystoreDrivingRepository(context, clock, retention)

    private fun session(id: String, state: DrivingSessionState = DrivingSessionState.Active, endedAt: Instant? = null, startedAt: Instant = now) =
        DrivingSession(DrivingSessionId(id), me, DrivingStartMode.UserStarted, startedAt, state, endedAt, EvidenceSummary(40, 38, 600, MovementLevel.Elevated, now), InteractionSummary(1, 2, now))

    @Before
    fun clean(): Unit = runBlocking { repo().reset() }

    @After
    fun tidy(): Unit = runBlocking { repo().reset() }

    @Test
    fun record_survivesANewInstance_andNothingReadableIsOnDisk(): Unit = runBlocking {
        val r = repo()
        r.update { it.copy(sessions = listOf(session("d1")), grants = listOf(DrivingShareGrant(DrivingGrantId("g1"), me, CircleId("c1"), now, null)), preferences = DrivingPreferences(false)) }
        assertEquals(DrivingStoreStatus.Ready, r.status.value)
        val raw = String(file.readBytes(), Charsets.ISO_8859_1)
        assertFalse(raw.contains("acct_") || raw.contains("d1") || raw.contains("c1"))
        val again = repo()
        val record = again.record.first()
        assertEquals(listOf("d1"), record.sessions.map { it.id.value })
        assertEquals(MovementLevel.Elevated, record.sessions.single().evidence.peakMovement)
        assertEquals(3, record.sessions.single().interactions.total)
        assertEquals(listOf("g1"), record.grants.map { it.id.value })
        assertFalse(record.preferences.distractionAwareness)
        assertFalse(File(file.parentFile, "driving.bin.tmp").exists())
    }

    @Test
    fun emptyStore_isReadyAndEmpty(): Unit = runBlocking {
        val r = repo()
        assertEquals(com.cirava.app.domain.driving.DrivingRecord.Empty, r.get())
        assertEquals(DrivingStoreStatus.Ready, r.status.value)
        assertFalse(file.exists())
    }

    @Test
    fun aTamperedFile_isCorrupt_refusesWrites_andResetRecovers(): Unit = runBlocking {
        repo().update { it.copy(sessions = listOf(session("d1"))) }
        val bytes = file.readBytes()
        bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 0x01).toByte()
        file.writeBytes(bytes)
        val r = repo()
        assertTrue(r.get().sessions.isEmpty())
        assertEquals(DrivingStoreStatus.Corrupt, r.status.value)
        assertThrows(DrivingStorageException::class.java) { runBlocking { r.update { it.copy(sessions = listOf(session("d2"))) } } }
        assertTrue(file.readBytes().contentEquals(bytes))
        r.reset()
        assertEquals(DrivingStoreStatus.Ready, r.status.value)
        r.update { it.copy(sessions = listOf(session("d2"))) }
        assertEquals(listOf("d2"), repo().get().sessions.map { it.id.value })
    }

    @Test
    fun retention_isAppliedOnWriteAndOnLoad(): Unit = runBlocking {
        val short = DrivingRetentionPolicy(Duration.ofDays(1), maxSessions = 2)
        val r = repo(short)
        val old = now.minus(Duration.ofDays(3))
        r.update {
            it.copy(sessions = listOf(
                session("old", DrivingSessionState.Completed, endedAt = old, startedAt = old.minusSeconds(60)),
                session("a", DrivingSessionState.Completed, endedAt = now.minusSeconds(300), startedAt = now.minusSeconds(360)),
                session("b", DrivingSessionState.Completed, endedAt = now.minusSeconds(200), startedAt = now.minusSeconds(260)),
                session("live")
            ))
        }
        assertEquals(listOf("live", "b"), r.get().sessions.map { it.id.value })
        assertEquals(listOf("live", "b"), repo(short).get().sessions.map { it.id.value })
    }
}
