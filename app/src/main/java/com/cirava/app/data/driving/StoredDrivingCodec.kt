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
class StoredDrivingCorruptException(cause: Throwable? = null) : Exception("Stored driving record failed decoding", cause)

/**
 * Plaintext serialisation of the driving record, applied before encryption. Hand-rolled
 * and versioned like the session, place and safety codecs: every deviation rejects the
 * whole record. Note what is *not* here: no coordinate, no speed value, no timestamps
 * of individual samples — a session is counts, a peak bucket and a few instants
 * (docs/adr/0025).
 */
internal object StoredDrivingCodec {

    const val VERSION: Byte = 1

    fun encode(record: DrivingRecord): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(VERSION.toInt())
            out.writeInt(record.sessions.size)
            record.sessions.forEach { s ->
                out.writeUTF(s.id.value)
                out.writeUTF(s.subject.value)
                out.writeByte(s.startMode.ordinal)
                out.writeLong(s.startedAt.toEpochMilli())
                out.writeByte(s.state.ordinal)
                out.writeOptionalInstant(s.endedAt)
                out.writeInt(s.evidence.sampleCount)
                out.writeInt(s.evidence.usableSampleCount)
                out.writeLong(s.evidence.movingSeconds)
                out.writeByte(s.evidence.peakMovement?.ordinal ?: -1)
                out.writeOptionalInstant(s.evidence.lastEvidenceAt)
                out.writeInt(s.interactions.appOpened)
                out.writeInt(s.interactions.screenOn)
                out.writeOptionalInstant(s.interactions.lastInteractionAt)
            }
            out.writeInt(record.grants.size)
            record.grants.forEach { g ->
                out.writeUTF(g.id.value)
                out.writeUTF(g.granter.value)
                out.writeUTF(g.circleId.value)
                out.writeLong(g.createdAt.toEpochMilli())
                out.writeOptionalInstant(g.expiresAt)
                out.writeByte(g.state.ordinal)
                out.writeOptionalInstant(g.revokedAt)
            }
            out.writeBoolean(record.preferences.distractionAwareness)
        }
        return bytes.toByteArray()
    }

    fun decode(bytes: ByteArray): DrivingRecord = try {
        DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            val version = input.readByte()
            if (version != VERSION) throw StoredDrivingCorruptException(IllegalStateException("Unsupported stored driving version $version"))
            val sessionCount = input.readInt()
            if (sessionCount < 0 || sessionCount > MAX_RECORDS) throw StoredDrivingCorruptException(IllegalStateException("Implausible session count"))
            val sessions = List(sessionCount) {
                val id = DrivingSessionId(input.readUTF())
                val subject = AccountId(input.readUTF())
                val startMode = DrivingStartMode.entries.getOrNull(input.readByte().toInt())
                    ?: throw StoredDrivingCorruptException(IllegalStateException("Unknown start mode"))
                val startedAt = Instant.ofEpochMilli(input.readLong())
                val state = DrivingSessionState.entries.getOrNull(input.readByte().toInt())
                    ?: throw StoredDrivingCorruptException(IllegalStateException("Unknown session state"))
                val endedAt = input.readOptionalInstant()
                val sampleCount = input.readInt()
                val usable = input.readInt()
                val movingSeconds = input.readLong()
                val peakOrdinal = input.readByte().toInt()
                val peak = if (peakOrdinal == -1) null else MovementLevel.entries.getOrNull(peakOrdinal)
                    ?: throw StoredDrivingCorruptException(IllegalStateException("Unknown movement level"))
                val lastEvidenceAt = input.readOptionalInstant()
                val appOpened = input.readInt()
                val screenOn = input.readInt()
                val lastInteractionAt = input.readOptionalInstant()
                DrivingSession(
                    id, subject, startMode, startedAt, state, endedAt,
                    EvidenceSummary(sampleCount, usable, movingSeconds, peak, lastEvidenceAt),
                    InteractionSummary(appOpened, screenOn, lastInteractionAt)
                )
            }
            val grantCount = input.readInt()
            if (grantCount < 0 || grantCount > MAX_RECORDS) throw StoredDrivingCorruptException(IllegalStateException("Implausible grant count"))
            val grants = List(grantCount) {
                val id = DrivingGrantId(input.readUTF())
                val granter = AccountId(input.readUTF())
                val circleId = CircleId(input.readUTF())
                val createdAt = Instant.ofEpochMilli(input.readLong())
                val expiresAt = input.readOptionalInstant()
                val state = DrivingGrantState.entries.getOrNull(input.readByte().toInt())
                    ?: throw StoredDrivingCorruptException(IllegalStateException("Unknown grant state"))
                val revokedAt = input.readOptionalInstant()
                DrivingShareGrant(id, granter, circleId, createdAt, expiresAt, state, revokedAt)
            }
            val preferences = DrivingPreferences(distractionAwareness = input.readBoolean())
            if (input.read() != -1) throw StoredDrivingCorruptException(IllegalStateException("Trailing bytes"))
            if (sessions.map { it.id }.toSet().size != sessions.size) throw StoredDrivingCorruptException(IllegalStateException("Duplicate session id"))
            if (grants.map { it.id }.toSet().size != grants.size) throw StoredDrivingCorruptException(IllegalStateException("Duplicate grant id"))
            DrivingRecord(sessions, grants, preferences)
        }
    } catch (e: StoredDrivingCorruptException) {
        throw e
    } catch (e: EOFException) {
        throw StoredDrivingCorruptException(e)
    } catch (e: UTFDataFormatException) {
        throw StoredDrivingCorruptException(e)
    } catch (e: IOException) {
        throw StoredDrivingCorruptException(e)
    } catch (e: IllegalArgumentException) {
        throw StoredDrivingCorruptException(e)
    } catch (e: DateTimeException) {
        // An instant outside the representable range: not a record this codec wrote.
        throw StoredDrivingCorruptException(e)
    }

    private fun DataOutputStream.writeOptionalInstant(instant: Instant?) {
        writeBoolean(instant != null)
        instant?.let { writeLong(it.toEpochMilli()) }
    }

    private fun DataInputStream.readOptionalInstant(): Instant? = if (readBoolean()) Instant.ofEpochMilli(readLong()) else null

    const val MAX_RECORDS = 10_000
}
