package com.cirava.app.data.driving

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.driving.DrivingGrantId
import com.cirava.app.domain.driving.DrivingGrantState
import com.cirava.app.domain.driving.DrivingPreferences
import com.cirava.app.domain.driving.DrivingRecord
import com.cirava.app.domain.driving.DrivingSession
import com.cirava.app.domain.driving.DrivingSessionId
import com.cirava.app.domain.driving.DrivingSessionState
import com.cirava.app.domain.driving.DrivingShareGrant
import com.cirava.app.domain.driving.DrivingStartMode
import com.cirava.app.domain.driving.EvidenceSummary
import com.cirava.app.domain.driving.InteractionSummary
import com.cirava.app.domain.driving.MovementLevel
import com.cirava.app.domain.identity.AccountId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/** The persisted layout: exact round trips, every deviation rejected whole, and no sample-level data anywhere in it. */
class StoredDrivingCodecTest {

    private val now = Instant.parse("2026-09-17T12:00:00Z")
    private val me = AccountId("acct_me")
    private val circle = CircleId("c1")

    private val full = DrivingRecord(
        sessions = listOf(
            DrivingSession(DrivingSessionId("d1"), me, DrivingStartMode.UserStarted, now),
            DrivingSession(
                DrivingSessionId("d2"), me, DrivingStartMode.UserStarted, now.minusSeconds(7200), DrivingSessionState.Completed, now.minusSeconds(3600),
                EvidenceSummary(120, 110, 2400, MovementLevel.Elevated, now.minusSeconds(3610)), InteractionSummary(2, 3, now.minusSeconds(4000))
            ),
            DrivingSession(DrivingSessionId("d3"), me, DrivingStartMode.UserStarted, now.minusSeconds(90000), DrivingSessionState.Abandoned, now.minusSeconds(82800))
        ),
        grants = listOf(
            DrivingShareGrant(DrivingGrantId("g1"), me, circle, now.minusSeconds(500), null),
            DrivingShareGrant(DrivingGrantId("g2"), me, CircleId("c2"), now.minusSeconds(900), now.plusSeconds(900), DrivingGrantState.Revoked, now.minusSeconds(100))
        ),
        preferences = DrivingPreferences(distractionAwareness = false)
    )

    @Test
    fun `round-trips exactly, including the empty record`() {
        assertEquals(full, StoredDrivingCodec.decode(StoredDrivingCodec.encode(full)))
        assertEquals(DrivingRecord.Empty, StoredDrivingCodec.decode(StoredDrivingCodec.encode(DrivingRecord.Empty)))
    }

    @Test
    fun `the record holds counts and instants, never a coordinate or a speed value`() {
        val bytes = StoredDrivingCodec.encode(full)
        val text = String(bytes, Charsets.ISO_8859_1)
        // Nothing in the layout can carry a position or a speed: the model has no field for them.
        assertFalse(text.contains("48.8") || text.contains("2.29") || text.contains("m/s"))
        assertTrue(bytes.size < 600)
    }

    @Test
    fun `a wrong version, truncation, trailing bytes, bad ordinals and duplicate ids are all corrupt`() {
        val bytes = StoredDrivingCodec.encode(full)
        assertThrows(StoredDrivingCorruptException::class.java) { StoredDrivingCodec.decode(byteArrayOf()) }
        assertThrows(StoredDrivingCorruptException::class.java) { StoredDrivingCodec.decode(bytes.copyOf().also { it[0] = 9 }) }
        assertThrows(StoredDrivingCorruptException::class.java) { StoredDrivingCodec.decode(bytes.copyOf(bytes.size - 1)) }
        assertThrows(StoredDrivingCorruptException::class.java) { StoredDrivingCodec.decode(bytes + byteArrayOf(0)) }
        assertThrows(StoredDrivingCorruptException::class.java) { StoredDrivingCodec.decode(bytes.copyOf(30)) }
        var rejected = 0
        for (i in 1 until bytes.size step 5) {
            val flipped = bytes.copyOf().also { it[i] = (it[i].toInt() xor 0x55).toByte() }
            val decoded = runCatching { StoredDrivingCodec.decode(flipped) }
            if (decoded.isFailure) rejected += 1 else assertFalse(decoded.getOrThrow() == full)
        }
        assertTrue(rejected > 0)
        assertThrows(StoredDrivingCorruptException::class.java) { StoredDrivingCodec.decode(StoredDrivingCodec.encode(full.copy(sessions = full.sessions + full.sessions.first()))) }
        assertThrows(StoredDrivingCorruptException::class.java) { StoredDrivingCodec.decode(StoredDrivingCodec.encode(full.copy(grants = full.grants + full.grants.first()))) }
    }
}
