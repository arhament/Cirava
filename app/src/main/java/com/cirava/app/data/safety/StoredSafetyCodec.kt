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
import com.cirava.app.domain.safety.SafetySession
import com.cirava.app.domain.safety.SafetySessionId
import com.cirava.app.domain.safety.SafetySessionKind
import com.cirava.app.domain.safety.SafetySessionState
import com.cirava.app.domain.safety.SafetyWatch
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
class StoredSafetyCorruptException(cause: Throwable? = null) : Exception("Stored safety records failed decoding", cause)

/** The whole persisted safety state: sessions and alerts together, one record. */
data class StoredSafety(val sessions: List<SafetySession>, val alerts: List<SafetyAlert>) {
    companion object {
        val Empty = StoredSafety(emptyList(), emptyList())
    }
}

/**
 * Plaintext serialisation of the safety record, applied *before* encryption.
 *
 * Hand-rolled and versioned, like `StoredPlacesCodec`: every failure — a version
 * byte other than [VERSION], an unknown ordinal, a domain invariant violation, a
 * duplicate id, trailing bytes — rejects the whole record as
 * [StoredSafetyCorruptException]. A half-read safety state is worse than none.
 */
internal object StoredSafetyCodec {

    /** 2 adds what a session watches for its own completion (Phase 18). 1 is still read: it watched nothing. */
    const val VERSION: Byte = 2
    private const val VERSION_1: Byte = 1

    fun encode(stored: StoredSafety): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(VERSION.toInt())
            out.writeInt(stored.sessions.size)
            stored.sessions.forEach { s ->
                out.writeUTF(s.id.value)
                out.writeUTF(s.subject.value)
                out.writeUTF(s.audience.value)
                when (val kind = s.kind) {
                    SafetySessionKind.CheckIn -> out.writeByte(0)
                    is SafetySessionKind.Journey -> { out.writeByte(1); out.writeUTF(kind.destinationLabel) }
                }
                out.writeBoolean(s.note != null)
                s.note?.let(out::writeUTF)
                out.writeLong(s.createdAt.toEpochMilli())
                out.writeLong(s.expectedUntil.toEpochMilli())
                out.writeByte(s.state.ordinal)
                out.writeOptionalInstant(s.endedAt)
                out.writeOptionalInstant(s.missedObservedAt)
                when (val watch = s.watching) {
                    null -> out.writeByte(0)
                    is SafetyWatch.ArrivingAtPlace -> { out.writeByte(1); out.writeUTF(watch.placeId) }
                    is SafetyWatch.Trip -> { out.writeByte(2); out.writeUTF(watch.tripId) }
                }
            }
            out.writeInt(stored.alerts.size)
            stored.alerts.forEach { a ->
                out.writeUTF(a.id.value)
                out.writeUTF(a.subject.value)
                out.writeUTF(a.audience.value)
                when (val cause = a.cause) {
                    is SafetyAlertCause.MissedCheckIn -> { out.writeByte(0); out.writeUTF(cause.sessionId.value) }
                    SafetyAlertCause.HelpRequested -> out.writeByte(1)
                    is SafetyAlertCause.RouteDeviation -> { out.writeByte(2); out.writeUTF(cause.sessionId.value) }
                }
                out.writeLong(a.createdAt.toEpochMilli())
                out.writeByte(a.state.ordinal)
                out.writeInt(a.acknowledgements.size)
                a.acknowledgements.forEach { ack -> out.writeUTF(ack.by.value); out.writeLong(ack.at.toEpochMilli()) }
                out.writeOptionalInstant(a.resolvedAt)
                out.writeByte(a.resolution?.ordinal ?: -1)
                out.writeInt(a.deliveries.size)
                a.deliveries.forEach { (who, status) -> out.writeUTF(who.value); out.writeByte(status.ordinal) }
            }
        }
        return bytes.toByteArray()
    }

    fun decode(bytes: ByteArray): StoredSafety = try {
        DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            val version = input.readByte()
            if (version != VERSION && version != VERSION_1) throw StoredSafetyCorruptException(IllegalStateException("Unsupported stored safety version $version"))
            val sessionCount = input.readInt()
            if (sessionCount < 0 || sessionCount > MAX_RECORDS) throw StoredSafetyCorruptException(IllegalStateException("Implausible session count"))
            val sessions = List(sessionCount) {
                val id = SafetySessionId(input.readUTF())
                val subject = AccountId(input.readUTF())
                val audience = CircleId(input.readUTF())
                val kind = when (input.readByte().toInt()) {
                    0 -> SafetySessionKind.CheckIn
                    1 -> SafetySessionKind.Journey(input.readUTF())
                    else -> throw StoredSafetyCorruptException(IllegalStateException("Unknown session kind"))
                }
                val note = if (input.readFlag()) input.readUTF() else null
                val createdAt = Instant.ofEpochMilli(input.readLong())
                val expectedUntil = Instant.ofEpochMilli(input.readLong())
                val state = SafetySessionState.entries.getOrNull(input.readByte().toInt())
                    ?: throw StoredSafetyCorruptException(IllegalStateException("Unknown session state"))
                val endedAt = input.readOptionalInstant()
                val missedObservedAt = input.readOptionalInstant()
                val watching = if (version == VERSION_1) null else when (input.readByte().toInt()) {
                    0 -> null
                    1 -> SafetyWatch.ArrivingAtPlace(input.readUTF())
                    2 -> SafetyWatch.Trip(input.readUTF())
                    else -> throw StoredSafetyCorruptException(IllegalStateException("Unknown session watch"))
                }
                SafetySession(id, subject, audience, kind, note, createdAt, expectedUntil, state, endedAt, missedObservedAt, watching)
            }
            val alertCount = input.readInt()
            if (alertCount < 0 || alertCount > MAX_RECORDS) throw StoredSafetyCorruptException(IllegalStateException("Implausible alert count"))
            val alerts = List(alertCount) {
                val id = SafetyAlertId(input.readUTF())
                val subject = AccountId(input.readUTF())
                val audience = CircleId(input.readUTF())
                val cause = when (input.readByte().toInt()) {
                    0 -> SafetyAlertCause.MissedCheckIn(SafetySessionId(input.readUTF()))
                    1 -> SafetyAlertCause.HelpRequested
                    2 -> SafetyAlertCause.RouteDeviation(SafetySessionId(input.readUTF()))
                    else -> throw StoredSafetyCorruptException(IllegalStateException("Unknown alert cause"))
                }
                val createdAt = Instant.ofEpochMilli(input.readLong())
                val state = SafetyAlertState.entries.getOrNull(input.readByte().toInt())
                    ?: throw StoredSafetyCorruptException(IllegalStateException("Unknown alert state"))
                val ackCount = input.readInt()
                if (ackCount < 0 || ackCount > MAX_RECORDS) throw StoredSafetyCorruptException(IllegalStateException("Implausible acknowledgement count"))
                val acks = List(ackCount) { Acknowledgement(AccountId(input.readUTF()), Instant.ofEpochMilli(input.readLong())) }
                val resolvedAt = input.readOptionalInstant()
                val resolutionOrdinal = input.readByte().toInt()
                val resolution = if (resolutionOrdinal == -1) null else SafetyAlertResolution.entries.getOrNull(resolutionOrdinal)
                    ?: throw StoredSafetyCorruptException(IllegalStateException("Unknown resolution"))
                val deliveryCount = input.readInt()
                if (deliveryCount < 0 || deliveryCount > MAX_RECORDS) throw StoredSafetyCorruptException(IllegalStateException("Implausible delivery count"))
                val deliveries = List(deliveryCount) {
                    val who = AccountId(input.readUTF())
                    val status = DeliveryStatus.entries.getOrNull(input.readByte().toInt())
                        ?: throw StoredSafetyCorruptException(IllegalStateException("Unknown delivery status"))
                    who to status
                }.toMap()
                if (deliveries.size != deliveryCount) throw StoredSafetyCorruptException(IllegalStateException("Duplicate delivery entry"))
                SafetyAlert(id, subject, audience, cause, createdAt, state, acks, resolvedAt, resolution, deliveries)
            }
            if (input.read() != -1) throw StoredSafetyCorruptException(IllegalStateException("Trailing bytes"))
            if (sessions.map { it.id }.toSet().size != sessions.size) throw StoredSafetyCorruptException(IllegalStateException("Duplicate session id"))
            if (alerts.map { it.id }.toSet().size != alerts.size) throw StoredSafetyCorruptException(IllegalStateException("Duplicate alert id"))
            StoredSafety(sessions, alerts)
        }
    } catch (e: StoredSafetyCorruptException) {
        throw e
    } catch (e: EOFException) {
        throw StoredSafetyCorruptException(e)
    } catch (e: UTFDataFormatException) {
        throw StoredSafetyCorruptException(e)
    } catch (e: IOException) {
        throw StoredSafetyCorruptException(e)
    } catch (e: IllegalArgumentException) {
        throw StoredSafetyCorruptException(e)
    } catch (e: DateTimeException) {
        // An instant outside the representable range: not a record this codec wrote.
        throw StoredSafetyCorruptException(e)
    }

    private fun DataOutputStream.writeOptionalInstant(instant: Instant?) {
        writeBoolean(instant != null)
        instant?.let { writeLong(it.toEpochMilli()) }
    }

    private fun DataInputStream.readOptionalInstant(): Instant? = if (readFlag()) Instant.ofEpochMilli(readLong()) else null

    /**
     * A boolean written by [DataOutputStream.writeBoolean]: exactly 0 or 1. `readBoolean` reads any
     * non-zero byte as true, so a corrupted flag decoded to the same record and the corruption went
     * unnoticed — the one outcome this codec exists to prevent.
     */
    private fun DataInputStream.readFlag(): Boolean = when (readByte().toInt()) {
        0 -> false
        1 -> true
        else -> throw StoredSafetyCorruptException(IllegalStateException("Malformed flag"))
    }

    /** A sanity bound, not a product limit: a count above it can only be corruption (retention keeps far fewer). */
    const val MAX_RECORDS = 10_000
}
