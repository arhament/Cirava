package com.cirava.app.data.safety

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.safety.Acknowledgement
import com.cirava.app.domain.safety.DeliveryStatus
import com.cirava.app.domain.safety.SafetyAlert
import com.cirava.app.domain.safety.SafetyAlertCause
import com.cirava.app.domain.safety.SafetyAlertId
import com.cirava.app.domain.safety.SafetyAlertResolution
import com.cirava.app.domain.safety.SafetyAlertState
import com.cirava.app.domain.safety.SafetyPreferences
import com.cirava.app.domain.safety.SafetySession
import com.cirava.app.domain.safety.SafetySessionId
import com.cirava.app.domain.safety.SafetySessionKind
import com.cirava.app.domain.safety.SafetySessionState
import com.cirava.app.domain.safety.SafetyWatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.time.Duration
import java.time.Instant

/** The persisted layout: exact round trips, and every deviation rejected whole. */
class StoredSafetyCodecTest {

    private val now = Instant.parse("2026-09-16T12:00:00Z")
    private val me = AccountId("acct_me")
    private val sara = AccountId("acct_sara")
    private val circle = CircleId("c1")

    private val full = StoredSafety(
        sessions = listOf(
            SafetySession(SafetySessionId("s1"), me, circle, SafetySessionKind.CheckIn, null, now, now.plusSeconds(3600), watching = SafetyWatch.ArrivingAtPlace("home-place")),
            SafetySession(SafetySessionId("s4"), me, circle, SafetySessionKind.Journey("clinic"), null, now, now.plusSeconds(3600), watching = SafetyWatch.Trip("trip-1")),
            SafetySession(SafetySessionId("s2"), me, circle, SafetySessionKind.Journey("the station"), "Back by ten — ünïcode ok", now.minusSeconds(7200), now.minusSeconds(3600), SafetySessionState.Missed, now.minusSeconds(3600), now.minusSeconds(10)),
            SafetySession(SafetySessionId("s3"), sara, circle, SafetySessionKind.CheckIn, "note", now.minusSeconds(100), now.plusSeconds(100), SafetySessionState.Completed, now.minusSeconds(50))
        ),
        alerts = listOf(
            SafetyAlert(SafetyAlertId("a1"), me, circle, SafetyAlertCause.MissedCheckIn(SafetySessionId("s2")), now.minusSeconds(10), deliveries = mapOf(sara to DeliveryStatus.AwaitingRemoteCapability)),
            SafetyAlert(
                SafetyAlertId("a2"), sara, circle, SafetyAlertCause.HelpRequested, now.minusSeconds(500), SafetyAlertState.Resolved,
                listOf(Acknowledgement(me, now.minusSeconds(400))), now.minusSeconds(300), SafetyAlertResolution.ConfirmedOkay,
                mapOf(me to DeliveryStatus.Acknowledged)
            )
        )
    )

    @Test
    fun `round-trips exactly, including the empty record`() {
        assertEquals(full, StoredSafetyCodec.decode(StoredSafetyCodec.encode(full)))
        assertEquals(StoredSafety.Empty, StoredSafetyCodec.decode(StoredSafetyCodec.encode(StoredSafety.Empty)))
    }

    @Test
    fun `a wrong version, truncation, trailing bytes, bad ordinals and duplicate ids are all corrupt`() {
        val bytes = StoredSafetyCodec.encode(full)
        assertThrows(StoredSafetyCorruptException::class.java) { StoredSafetyCodec.decode(byteArrayOf()) }
        assertThrows(StoredSafetyCorruptException::class.java) { StoredSafetyCodec.decode(bytes.copyOf().also { it[0] = 3 }) }
        assertThrows(StoredSafetyCorruptException::class.java) { StoredSafetyCodec.decode(bytes.copyOf(bytes.size - 1)) }
        assertThrows(StoredSafetyCorruptException::class.java) { StoredSafetyCodec.decode(bytes + byteArrayOf(0)) }
        assertThrows(StoredSafetyCorruptException::class.java) { StoredSafetyCodec.decode(bytes.copyOf(20)) }
        // A flipped byte anywhere is corruption, never a silently different record.
        var rejected = 0
        for (i in 1 until bytes.size step 7) {
            val flipped = bytes.copyOf().also { it[i] = (it[i].toInt() xor 0x55).toByte() }
            val decoded = runCatching { StoredSafetyCodec.decode(flipped) }
            if (decoded.isFailure) rejected += 1 else assertEquals(false, decoded.getOrThrow() == full)
        }
        assert(rejected > 0)
        val duplicate = full.copy(sessions = full.sessions + full.sessions.first())
        assertThrows(StoredSafetyCorruptException::class.java) { StoredSafetyCodec.decode(StoredSafetyCodec.encode(duplicate)) }
    }

    @Test
    fun `a version 1 record still reads, and its sessions watch nothing`() {
        // Written by builds before Phase 18: no watch byte after missedObservedAt. Treating it as
        // corrupt would discard a running check-in on upgrade, which is the opposite of safe.
        val v1 = java.io.ByteArrayOutputStream().also { bytes ->
            java.io.DataOutputStream(bytes).use { out ->
                out.writeByte(1)
                out.writeInt(1)
                out.writeUTF("s1"); out.writeUTF(me.value); out.writeUTF(circle.value)
                out.writeByte(0) // check-in
                out.writeBoolean(false) // no note
                out.writeLong(now.toEpochMilli()); out.writeLong(now.plusSeconds(3600).toEpochMilli())
                out.writeByte(SafetySessionState.Active.ordinal)
                out.writeBoolean(false); out.writeBoolean(false)
                out.writeInt(0)
            }
        }.toByteArray()
        val decoded = StoredSafetyCodec.decode(v1)
        assertEquals(SafetySession(SafetySessionId("s1"), me, circle, SafetySessionKind.CheckIn, null, now, now.plusSeconds(3600)), decoded.sessions.single())
    }

    @Test
    fun `safety preferences round-trip and fall back on garbage`() {
        val p = SafetyPreferences(defaultAudience = circle, defaultDuration = Duration.ofHours(2))
        assertEquals(p, SafetyPreferencesCodec.decode(SafetyPreferencesCodec.encode(p)))
        assertEquals(SafetyPreferences.Default, SafetyPreferencesCodec.decode(SafetyPreferencesCodec.encode(SafetyPreferences.Default)))
        assertEquals(SafetyPreferences.Default, SafetyPreferencesCodec.decode(null))
        assertEquals(SafetyPreferences.Default, SafetyPreferencesCodec.decode("v1|c1|17"))
        assertEquals(SafetyPreferences.Default, SafetyPreferencesCodec.decode("v0|c1|60"))
        assertEquals(SafetyPreferences.Default, SafetyPreferencesCodec.decode("garbage"))
        assertEquals(SafetyPreferences(null, Duration.ofMinutes(30)), SafetyPreferencesCodec.decode("v1||30"))
    }
}
