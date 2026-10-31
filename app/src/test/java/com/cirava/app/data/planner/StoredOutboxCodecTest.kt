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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * The queue's file format (docs/adr/0044).
 *
 * It has to survive an app update, a torn write and a tampered file, so every one of those
 * is a case here. The rule it enforces is fail-closed: anything that is not exactly what
 * this codec wrote is rejected whole, because half a queue is half of somebody's intent
 * and acting on that is a decision nobody made.
 */
class StoredOutboxCodecTest {

    private val at = Instant.parse("2026-09-26T12:00:00Z")
    private val circle = CircleId("circle_1")
    private val me = AccountId("acct_me")

    private val everyKind = listOf(
        PendingOperation.Respond(GatheringId("g1"), Rsvp.Going, shareArrival = true, queuedAt = at),
        PendingOperation.CreateTask(
            circle,
            Task(TaskId("t1"), circle, me, "Take the bins out", dueAt = at.plusSeconds(3_600), createdAt = at, updatedAt = at),
            at.plusSeconds(1)
        ),
        PendingOperation.SetTaskCompleted(TaskId("t2"), completed = true, queuedAt = at.plusSeconds(2)),
        PendingOperation.AddShoppingItem(
            ShoppingListId("l1"),
            ShoppingItem(ShoppingItemId("i1"), ShoppingListId("l1"), "Milk", quantity = "2", addedBy = me, createdAt = at, updatedAt = at),
            at.plusSeconds(3)
        ),
        PendingOperation.SetItemCompleted(ShoppingItemId("i2"), completed = false, queuedAt = at.plusSeconds(4)),
        PendingOperation.RemoveShoppingItem(ShoppingItemId("i3"), queuedAt = at.plusSeconds(4)),
        PendingOperation.PostAnnouncement(
            circle,
            Announcement(AnnouncementId("a1"), circle, me, "Dinner is at 7", postedAt = at, expiresAt = at.plusSeconds(86_400)),
            at.plusSeconds(5)
        )
    )

    @Test
    fun `every kind of pending change survives a round trip`() {
        val decoded = StoredOutboxCodec.decode(StoredOutboxCodec.encode(everyKind))

        assertEquals(everyKind.size, decoded.size)
        assertEquals(everyKind.map { it.key }, decoded.map { it.key })
        assertEquals(everyKind.map { it.queuedAt }, decoded.map { it.queuedAt })
    }

    @Test
    fun `an answer keeps both the answer and the separate choice about sharing`() {
        val original = PendingOperation.Respond(GatheringId("g1"), Rsvp.Maybe, shareArrival = false, queuedAt = at)

        val decoded = StoredOutboxCodec.decode(StoredOutboxCodec.encode(listOf(original))).single()

        assertEquals(original, decoded)
    }

    @Test
    fun `optional fields survive being absent`() {
        val noExtras = listOf(
            PendingOperation.CreateTask(
                circle, Task(TaskId("t1"), circle, me, "Someday", dueAt = null, createdAt = at, updatedAt = at), at
            ),
            PendingOperation.AddShoppingItem(
                ShoppingListId("l1"),
                ShoppingItem(ShoppingItemId("i1"), ShoppingListId("l1"), "Milk", quantity = null, addedBy = me, createdAt = at, updatedAt = at),
                at
            ),
            PendingOperation.PostAnnouncement(
                circle, Announcement(AnnouncementId("a1"), circle, me, "No end", postedAt = at, expiresAt = null), at
            )
        )

        val decoded = StoredOutboxCodec.decode(StoredOutboxCodec.encode(noExtras))

        assertEquals(3, decoded.size)
        assertEquals(null, (decoded[0] as PendingOperation.CreateTask).task.dueAt)
        assertEquals(null, (decoded[1] as PendingOperation.AddShoppingItem).item.quantity)
        assertEquals(null, (decoded[2] as PendingOperation.PostAnnouncement).announcement.expiresAt)
    }

    @Test
    fun `an empty queue round-trips as an empty queue`() {
        assertTrue(StoredOutboxCodec.decode(StoredOutboxCodec.encode(emptyList())).isEmpty())
    }

    @Test
    fun `a truncated file is rejected whole, never half-read`() {
        val bytes = StoredOutboxCodec.encode(everyKind)

        assertThrows(StoredOutboxCorruptException::class.java) {
            StoredOutboxCodec.decode(bytes.copyOf(bytes.size / 2))
        }
    }

    @Test
    fun `trailing bytes mean this is not what was written`() {
        val bytes = StoredOutboxCodec.encode(everyKind)

        assertThrows(StoredOutboxCorruptException::class.java) {
            StoredOutboxCodec.decode(bytes + byteArrayOf(0))
        }
    }

    @Test
    fun `a version this codec never wrote is rejected rather than guessed at`() {
        val bytes = StoredOutboxCodec.encode(everyKind)
        val fromTheFuture = bytes.copyOf().also { it[0] = 99 }

        assertThrows(StoredOutboxCorruptException::class.java) { StoredOutboxCodec.decode(fromTheFuture) }
    }

    @Test
    fun `an unknown kind is rejected rather than skipped`() {
        val bytes = StoredOutboxCodec.encode(listOf(everyKind.first()))
        // Byte layout: version, count (4), queuedAt (8), then the kind byte.
        val unknownKind = bytes.copyOf().also { it[13] = 77 }

        assertThrows(StoredOutboxCorruptException::class.java) { StoredOutboxCodec.decode(unknownKind) }
    }

    @Test
    fun `nonsense is rejected`() {
        assertThrows(StoredOutboxCorruptException::class.java) {
            StoredOutboxCodec.decode("not a queue at all".toByteArray())
        }
        assertThrows(StoredOutboxCorruptException::class.java) { StoredOutboxCodec.decode(ByteArray(0)) }
    }

    @Test
    fun `a key identifies the intent, so the same intent twice collapses`() {
        val going = PendingOperation.Respond(GatheringId("g1"), Rsvp.Going, shareArrival = false, queuedAt = at)
        val changedMind = PendingOperation.Respond(GatheringId("g1"), Rsvp.Declined, shareArrival = false, queuedAt = at.plusSeconds(60))
        val different = PendingOperation.Respond(GatheringId("g2"), Rsvp.Going, shareArrival = false, queuedAt = at)

        assertEquals("the same gathering is the same intent", going.key, changedMind.key)
        assertNotEquals("a different gathering is not", going.key, different.key)
    }

    @Test
    fun `a completion and a creation of the same task are different intents`() {
        val create = PendingOperation.CreateTask(
            circle, Task(TaskId("t1"), circle, me, "Bins", createdAt = at, updatedAt = at), at
        )
        val complete = PendingOperation.SetTaskCompleted(TaskId("t1"), completed = true, queuedAt = at)

        // Collapsing these together would lose the creation and leave a completion of nothing.
        assertNotEquals(create.key, complete.key)
    }
}
