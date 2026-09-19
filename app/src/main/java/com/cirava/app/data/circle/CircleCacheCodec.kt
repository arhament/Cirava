package com.cirava.app.data.circle

import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleEvent
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.CircleKind
import com.cirava.app.domain.circle.CircleLifecycle
import com.cirava.app.domain.circle.Invitation
import com.cirava.app.domain.circle.InvitationId
import com.cirava.app.domain.circle.InvitationState
import com.cirava.app.domain.circle.InvitationToken
import com.cirava.app.domain.circle.Membership
import com.cirava.app.domain.circle.MembershipState
import com.cirava.app.domain.circle.Role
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

/** Thrown for any byte sequence that is not exactly a valid cache record. The caller fails closed to an empty cache. */
class CircleCacheCorruptException(cause: Throwable? = null) : Exception("Stored circle cache failed decoding", cause)

/** What the phone keeps of what the server last said (docs/adr/0034). */
data class CircleCache(
    val circles: List<Circle>,
    val memberships: List<Membership>,
    val invitations: List<Invitation>,
    val events: List<CircleEvent>,
    /** Server event ids already turned into local events, so a re-sync never announces twice. */
    val seenEventIds: Set<String>,
    val lastSyncedAt: Instant?
) {
    companion object {
        val EMPTY = CircleCache(emptyList(), emptyList(), emptyList(), emptyList(), emptySet(), null)

        /** The token of an invitation this device never held: created elsewhere, or lost. Cannot be shared from here. */
        const val UNKNOWN_TOKEN = "unavailable-on-this-device"
    }
}

/**
 * Plaintext serialisation of the whole circle cache, applied *before* encryption.
 * Versioned, hand-rolled like the other record codecs; any deviation rejects the whole
 * record, and the repository then starts empty and re-syncs — a cache is never worth
 * trusting half of.
 */
internal object CircleCacheCodec {

    const val VERSION: Byte = 1

    fun encode(cache: CircleCache): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(VERSION.toInt())
            out.writeLong(cache.lastSyncedAt?.toEpochMilli() ?: Long.MIN_VALUE)
            out.writeInt(cache.circles.size)
            cache.circles.forEach { c ->
                out.writeUTF(c.id.value); out.writeUTF(c.displayName)
                val temp = c.kind as? CircleKind.Temporary
                out.writeBoolean(temp != null); temp?.let { out.writeLong(it.expiresAt.toEpochMilli()) }
                out.writeUTF(c.createdBy.value); out.writeLong(c.createdAt.toEpochMilli()); out.writeByte(c.lifecycle.ordinal)
            }
            out.writeInt(cache.memberships.size)
            cache.memberships.forEach { m ->
                out.writeUTF(m.circleId.value); out.writeUTF(m.accountId.value); out.writeByte(m.role.ordinal); out.writeByte(m.state.ordinal)
                out.writeLong(m.since.toEpochMilli()); out.writeLong(m.updatedAt.toEpochMilli())
            }
            out.writeInt(cache.invitations.size)
            cache.invitations.forEach { i ->
                out.writeUTF(i.id.value); out.writeUTF(i.circleId.value); out.writeUTF(i.inviter.value)
                out.writeBoolean(i.recipient != null); i.recipient?.let { out.writeUTF(it.value) }
                out.writeUTF(i.token.expose()); out.writeLong(i.createdAt.toEpochMilli()); out.writeLong(i.expiresAt.toEpochMilli())
                out.writeByte(i.state.ordinal); out.writeInt(i.maxUses); out.writeInt(i.uses)
            }
            val events = cache.events.filter(::isCacheable)
            out.writeInt(events.size)
            events.forEach { e -> writeEvent(out, e) }
            out.writeInt(cache.seenEventIds.size)
            cache.seenEventIds.sorted().forEach(out::writeUTF)
        }
        return bytes.toByteArray()
    }

    fun decode(bytes: ByteArray): CircleCache = try {
        DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            val version = input.readByte()
            if (version != VERSION) throw CircleCacheCorruptException(IllegalStateException("Unsupported circle cache version $version"))
            val synced = input.readLong().let { if (it == Long.MIN_VALUE) null else Instant.ofEpochMilli(it) }
            val circles = List(input.readInt().checked()) {
                val id = CircleId(input.readUTF()); val name = input.readUTF()
                val kind = if (input.readBoolean()) CircleKind.Temporary(Instant.ofEpochMilli(input.readLong())) else CircleKind.Permanent
                Circle(id, name, kind, AccountId(input.readUTF()), Instant.ofEpochMilli(input.readLong()), enumAt<CircleLifecycle>(input.readByte().toInt()))
            }
            val memberships = List(input.readInt().checked()) {
                Membership(CircleId(input.readUTF()), AccountId(input.readUTF()), enumAt<Role>(input.readByte().toInt()), enumAt<MembershipState>(input.readByte().toInt()),
                    Instant.ofEpochMilli(input.readLong()), Instant.ofEpochMilli(input.readLong()))
            }
            val invitations = List(input.readInt().checked()) {
                val id = InvitationId(input.readUTF()); val circle = CircleId(input.readUTF()); val inviter = AccountId(input.readUTF())
                val recipient = if (input.readBoolean()) AccountId(input.readUTF()) else null
                val token = InvitationToken.fromExposed(input.readUTF())
                Invitation(id, circle, inviter, recipient, token, Instant.ofEpochMilli(input.readLong()), Instant.ofEpochMilli(input.readLong()),
                    enumAt<InvitationState>(input.readByte().toInt()), input.readInt(), input.readInt())
            }
            val events = List(input.readInt().checked()) { readEvent(input) }
            val seen = List(input.readInt().checked()) { input.readUTF() }.toSet()
            if (input.read() != -1) throw CircleCacheCorruptException(IllegalStateException("Trailing bytes after circle cache"))
            CircleCache(circles, memberships, invitations, events, seen, synced)
        }
    } catch (e: CircleCacheCorruptException) {
        throw e
    } catch (e: EOFException) {
        throw CircleCacheCorruptException(e)
    } catch (e: UTFDataFormatException) {
        throw CircleCacheCorruptException(e)
    } catch (e: IOException) {
        throw CircleCacheCorruptException(e)
    } catch (e: IllegalArgumentException) {
        throw CircleCacheCorruptException(e)
    } catch (e: DateTimeException) {
        throw CircleCacheCorruptException(e)
    } catch (e: IllegalStateException) {
        throw CircleCacheCorruptException(e)
    }

    private fun Int.checked(): Int = if (this in 0..100_000) this else throw CircleCacheCorruptException(IllegalStateException("Implausible count $this"))

    private inline fun <reified E : Enum<E>> enumAt(ordinal: Int): E =
        enumValues<E>().getOrNull(ordinal) ?: throw CircleCacheCorruptException(IllegalStateException("Unknown ${E::class.simpleName} ordinal $ordinal"))

    // Events: a kind byte, the common header, then the kind's own fields.
    private fun writeEvent(out: DataOutputStream, e: CircleEvent) {
        val kind = kinds.indexOfFirst { it.isInstance(e) }
        check(kind >= 0) { "not a cacheable event" }
        out.writeByte(kind)
        out.writeUTF(e.circleId.value)
        out.writeBoolean(e.actor != null); e.actor?.let { out.writeUTF(it.value) }
        out.writeLong(e.at.toEpochMilli())
        when (e) {
            is CircleEvent.CircleCreated -> { val t = e.kind as? CircleKind.Temporary; out.writeBoolean(t != null); t?.let { out.writeLong(it.expiresAt.toEpochMilli()) } }
            is CircleEvent.InvitationCreated -> { out.writeUTF(e.invitationId.value); out.writeBoolean(e.recipient != null); e.recipient?.let { out.writeUTF(it.value) } }
            is CircleEvent.InvitationAccepted -> { out.writeUTF(e.invitationId.value); out.writeByte(e.resultingState.ordinal) }
            is CircleEvent.InvitationDeclined -> out.writeUTF(e.invitationId.value)
            is CircleEvent.InvitationRevoked -> out.writeUTF(e.invitationId.value)
            is CircleEvent.MemberConfirmed -> out.writeUTF(e.member.value)
            is CircleEvent.MemberRoleChanged -> { out.writeUTF(e.member.value); out.writeByte(e.from.ordinal); out.writeByte(e.to.ordinal) }
            is CircleEvent.OwnershipTransferred -> out.writeUTF(e.to.value)
            is CircleEvent.MemberRemoved -> out.writeUTF(e.member.value)
            is CircleEvent.MembershipExpired -> out.writeUTF(e.member.value)
            is CircleEvent.CircleUpdated, is CircleEvent.CircleDissolved, is CircleEvent.CircleExpired, is CircleEvent.MemberLeft -> Unit
            is CircleEvent.LocationShareGranted, is CircleEvent.LocationShareRevoked -> Unit
        }
    }

    private fun readEvent(input: DataInputStream): CircleEvent {
        val kind = input.readByte().toInt()
        val type = kinds.getOrNull(kind) ?: throw CircleCacheCorruptException(IllegalStateException("Unknown event kind $kind"))
        val circleId = CircleId(input.readUTF())
        val actor = if (input.readBoolean()) AccountId(input.readUTF()) else null
        val at = Instant.ofEpochMilli(input.readLong())
        fun actor() = actor ?: throw CircleCacheCorruptException(IllegalStateException("Event without actor"))
        return when (type) {
            CircleEvent.CircleCreated::class -> CircleEvent.CircleCreated(circleId, actor(), at, if (input.readBoolean()) CircleKind.Temporary(Instant.ofEpochMilli(input.readLong())) else CircleKind.Permanent)
            CircleEvent.CircleUpdated::class -> CircleEvent.CircleUpdated(circleId, actor(), at)
            CircleEvent.CircleDissolved::class -> CircleEvent.CircleDissolved(circleId, actor(), at)
            CircleEvent.CircleExpired::class -> CircleEvent.CircleExpired(circleId, at)
            CircleEvent.InvitationCreated::class -> CircleEvent.InvitationCreated(circleId, actor(), at, InvitationId(input.readUTF()), if (input.readBoolean()) AccountId(input.readUTF()) else null)
            CircleEvent.InvitationAccepted::class -> CircleEvent.InvitationAccepted(circleId, actor(), at, InvitationId(input.readUTF()), enumAt<MembershipState>(input.readByte().toInt()))
            CircleEvent.InvitationDeclined::class -> CircleEvent.InvitationDeclined(circleId, actor(), at, InvitationId(input.readUTF()))
            CircleEvent.InvitationRevoked::class -> CircleEvent.InvitationRevoked(circleId, actor(), at, InvitationId(input.readUTF()))
            CircleEvent.MemberConfirmed::class -> CircleEvent.MemberConfirmed(circleId, actor(), at, AccountId(input.readUTF()))
            CircleEvent.MemberRoleChanged::class -> CircleEvent.MemberRoleChanged(circleId, actor(), at, AccountId(input.readUTF()), enumAt<Role>(input.readByte().toInt()), enumAt<Role>(input.readByte().toInt()))
            CircleEvent.OwnershipTransferred::class -> CircleEvent.OwnershipTransferred(circleId, actor(), at, AccountId(input.readUTF()))
            CircleEvent.MemberRemoved::class -> CircleEvent.MemberRemoved(circleId, actor(), at, AccountId(input.readUTF()))
            CircleEvent.MemberLeft::class -> CircleEvent.MemberLeft(circleId, actor(), at)
            CircleEvent.MembershipExpired::class -> CircleEvent.MembershipExpired(circleId, at, AccountId(input.readUTF()))
            else -> throw CircleCacheCorruptException(IllegalStateException("Unreadable event kind $kind"))
        }
    }

    /** Stable order: appending only. Grant events are local to Phase 5's repository and are not cached. */
    private val kinds = listOf(
        CircleEvent.CircleCreated::class, CircleEvent.CircleUpdated::class, CircleEvent.CircleDissolved::class, CircleEvent.CircleExpired::class,
        CircleEvent.InvitationCreated::class, CircleEvent.InvitationAccepted::class, CircleEvent.InvitationDeclined::class, CircleEvent.InvitationRevoked::class,
        CircleEvent.MemberConfirmed::class, CircleEvent.MemberRoleChanged::class, CircleEvent.OwnershipTransferred::class, CircleEvent.MemberRemoved::class,
        CircleEvent.MemberLeft::class, CircleEvent.MembershipExpired::class
    )

    fun isCacheable(e: CircleEvent) = kinds.any { it.isInstance(e) }
}
