package com.cirava.app.data.planner

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.planner.Announcement
import com.cirava.app.domain.planner.AnnouncementId
import com.cirava.app.domain.planner.GatheringId
import com.cirava.app.domain.planner.PendingOperation
import com.cirava.app.domain.planner.Rsvp
import com.cirava.app.domain.planner.ShoppingItem
import com.cirava.app.domain.planner.ShoppingItemId
import com.cirava.app.domain.planner.ShoppingListId
import com.cirava.app.domain.planner.Task
import com.cirava.app.domain.planner.TaskId
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.UTFDataFormatException
import java.time.DateTimeException
import java.time.Instant

/** Thrown for any byte sequence that is not exactly a valid queue. The caller fails closed. */
class StoredOutboxCorruptException(cause: Throwable? = null) : Exception("Stored planner outbox failed decoding", cause)

/**
 * Plaintext serialisation of the pending-operation queue, applied *before* encryption.
 *
 * Hand-rolled and versioned, like `StoredPlacesCodec` and `StoredSessionCodec`: a small,
 * stable layout whose every failure is reported as [StoredOutboxCorruptException]. A
 * version byte this codec never wrote, an unknown kind, a domain invariant violation or
 * trailing bytes all reject the whole queue — a half-read queue is worse than none,
 * because acting on half of somebody's intent is a decision nobody made.
 *
 * Written by hand rather than with a serialization plugin because this module has none
 * and because a queue that must survive an app update wants a layout that changes only
 * when someone decides it should.
 */
object StoredOutboxCodec {

    private const val VERSION: Byte = 1

    // Kinds are written as bytes, so renaming a domain class never changes the file format.
    private const val KIND_RSVP: Byte = 1
    private const val KIND_TASK_CREATE: Byte = 2
    private const val KIND_TASK_COMPLETE: Byte = 3
    private const val KIND_ITEM_ADD: Byte = 4
    private const val KIND_ITEM_COMPLETE: Byte = 5
    private const val KIND_ANNOUNCEMENT: Byte = 6
    private const val KIND_ITEM_REMOVE: Byte = 7

    fun encode(operations: List<PendingOperation>): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(VERSION.toInt())
            out.writeInt(operations.size)
            for (operation in operations) {
                out.writeLong(operation.queuedAt.toEpochMilli())
                when (operation) {
                    is PendingOperation.Respond -> {
                        out.writeByte(KIND_RSVP.toInt())
                        out.writeUTF(operation.gatheringId.value)
                        out.writeUTF(operation.answer.name)
                        out.writeBoolean(operation.shareArrival)
                    }
                    is PendingOperation.CreateTask -> {
                        out.writeByte(KIND_TASK_CREATE.toInt())
                        out.writeUTF(operation.circleId.value)
                        out.writeUTF(operation.task.id.value)
                        out.writeUTF(operation.task.creator.value)
                        out.writeUTF(operation.task.title)
                        out.writeBoolean(operation.task.dueAt != null)
                        operation.task.dueAt?.let { out.writeLong(it.toEpochMilli()) }
                    }
                    is PendingOperation.SetTaskCompleted -> {
                        out.writeByte(KIND_TASK_COMPLETE.toInt())
                        out.writeUTF(operation.taskId.value)
                        out.writeBoolean(operation.completed)
                    }
                    is PendingOperation.AddShoppingItem -> {
                        out.writeByte(KIND_ITEM_ADD.toInt())
                        out.writeUTF(operation.listId.value)
                        out.writeUTF(operation.item.id.value)
                        out.writeUTF(operation.item.addedBy.value)
                        out.writeUTF(operation.item.name)
                        out.writeBoolean(operation.item.quantity != null)
                        operation.item.quantity?.let { out.writeUTF(it) }
                    }
                    is PendingOperation.SetItemCompleted -> {
                        out.writeByte(KIND_ITEM_COMPLETE.toInt())
                        out.writeUTF(operation.itemId.value)
                        out.writeBoolean(operation.completed)
                    }
                    is PendingOperation.RemoveShoppingItem -> {
                        out.writeByte(KIND_ITEM_REMOVE.toInt())
                        out.writeUTF(operation.itemId.value)
                    }
                    is PendingOperation.PostAnnouncement -> {
                        out.writeByte(KIND_ANNOUNCEMENT.toInt())
                        out.writeUTF(operation.circleId.value)
                        out.writeUTF(operation.announcement.id.value)
                        out.writeUTF(operation.announcement.author.value)
                        out.writeUTF(operation.announcement.body)
                        out.writeBoolean(operation.announcement.expiresAt != null)
                        operation.announcement.expiresAt?.let { out.writeLong(it.toEpochMilli()) }
                    }
                }
            }
        }
        return bytes.toByteArray()
    }

    fun decode(bytes: ByteArray): List<PendingOperation> = try {
        val input = ByteArrayInputStream(bytes)
        val operations = DataInputStream(input).use { source ->
            val version = source.readByte()
            if (version != VERSION) throw StoredOutboxCorruptException()
            val count = source.readInt()
            if (count < 0 || count > MAX_ENTRIES) throw StoredOutboxCorruptException()
            val out = ArrayList<PendingOperation>(count)
            repeat(count) { out += source.readOperation() }
            // Trailing bytes mean this is not exactly what was written.
            if (source.read() != -1) throw StoredOutboxCorruptException()
            out
        }
        operations
    } catch (e: StoredOutboxCorruptException) {
        throw e
    } catch (e: EOFException) {
        throw StoredOutboxCorruptException(e)
    } catch (e: UTFDataFormatException) {
        throw StoredOutboxCorruptException(e)
    } catch (e: IOException) {
        throw StoredOutboxCorruptException(e)
    } catch (e: DateTimeException) {
        throw StoredOutboxCorruptException(e)
    } catch (e: IllegalArgumentException) {
        // A domain invariant the queue violates — a blank id, an empty title — is corruption.
        throw StoredOutboxCorruptException(e)
    }

    private fun DataInputStream.readOperation(): PendingOperation {
        val queuedAt = Instant.ofEpochMilli(readLong())
        return when (readByte()) {
            KIND_RSVP -> PendingOperation.Respond(
                GatheringId(readUTF()),
                runCatching { Rsvp.valueOf(readUTF()) }.getOrElse { throw StoredOutboxCorruptException(it) },
                readBoolean(),
                queuedAt
            )
            KIND_TASK_CREATE -> {
                val circleId = CircleId(readUTF())
                val taskId = TaskId(readUTF())
                val creator = AccountId(readUTF())
                val title = readUTF()
                val dueAt = if (readBoolean()) Instant.ofEpochMilli(readLong()) else null
                PendingOperation.CreateTask(
                    circleId,
                    Task(taskId, circleId, creator, title, dueAt = dueAt, createdAt = queuedAt, updatedAt = queuedAt),
                    queuedAt
                )
            }
            KIND_TASK_COMPLETE -> PendingOperation.SetTaskCompleted(TaskId(readUTF()), readBoolean(), queuedAt)
            KIND_ITEM_ADD -> {
                val listId = ShoppingListId(readUTF())
                val itemId = ShoppingItemId(readUTF())
                val addedBy = AccountId(readUTF())
                val name = readUTF()
                val quantity = if (readBoolean()) readUTF() else null
                PendingOperation.AddShoppingItem(
                    listId,
                    ShoppingItem(itemId, listId, name, quantity, addedBy = addedBy, createdAt = queuedAt, updatedAt = queuedAt),
                    queuedAt
                )
            }
            KIND_ITEM_COMPLETE -> PendingOperation.SetItemCompleted(ShoppingItemId(readUTF()), readBoolean(), queuedAt)
            KIND_ITEM_REMOVE -> PendingOperation.RemoveShoppingItem(ShoppingItemId(readUTF()), queuedAt)
            KIND_ANNOUNCEMENT -> {
                val circleId = CircleId(readUTF())
                val id = AnnouncementId(readUTF())
                val author = AccountId(readUTF())
                val body = readUTF()
                val expiresAt = if (readBoolean()) Instant.ofEpochMilli(readLong()) else null
                PendingOperation.PostAnnouncement(
                    circleId, Announcement(id, circleId, author, body, queuedAt, expiresAt), queuedAt
                )
            }
            else -> throw StoredOutboxCorruptException()
        }
    }

    /** A bound on what a single file may claim to hold, so a corrupt length cannot allocate wildly. */
    private const val MAX_ENTRIES = 1_000
}
