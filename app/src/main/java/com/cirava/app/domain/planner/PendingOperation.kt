package com.cirava.app.domain.planner

import com.cirava.app.domain.circle.CircleId
import java.time.Instant

/**
 * A planner change the phone accepted but the server has not confirmed (docs/adr/0044).
 *
 * **Why replaying these is safe.** Every operation carries the identifier the device
 * generated for it — the gathering's own id, the task's, the item's — and every server
 * write keyed on one of those is idempotent: a repeated create returns the existing
 * object, a repeated completion is the same completion. So a queue that retries after a
 * tunnel, a flat battery or a crash cannot produce two dinners or an un-ticked task. The
 * client-generated id is not a convenience; it is what makes the queue honest.
 *
 * Deliberately a small set. Only the things a person genuinely does while out of signal
 * are queued — answering an invitation, ticking a task, adding to the shopping. Editing
 * a gathering is **not** here: an edit built on a stale read is exactly what the server's
 * version check exists to refuse, and queuing it would mean replaying that refusal later
 * instead of telling the person now.
 */
sealed interface PendingOperation {
    /** When the person did it. Preserved so the queue drains in the order they acted. */
    val queuedAt: Instant

    /** A stable key, so the same intent enqueued twice collapses rather than stacking up. */
    val key: String

    data class Respond(
        val gatheringId: GatheringId,
        val answer: Rsvp,
        val shareArrival: Boolean,
        override val queuedAt: Instant
    ) : PendingOperation {
        // Keyed by the gathering: answering "going" then "can't" leaves only the later answer.
        override val key: String get() = "rsvp:${gatheringId.value}"
    }

    data class CreateTask(
        val circleId: CircleId,
        val task: Task,
        override val queuedAt: Instant
    ) : PendingOperation {
        override val key: String get() = "task.create:${task.id.value}"
    }

    data class SetTaskCompleted(
        val taskId: TaskId,
        val completed: Boolean,
        override val queuedAt: Instant
    ) : PendingOperation {
        override val key: String get() = "task.complete:${taskId.value}"
    }

    data class AddShoppingItem(
        val listId: ShoppingListId,
        val item: ShoppingItem,
        override val queuedAt: Instant
    ) : PendingOperation {
        override val key: String get() = "item.add:${item.id.value}"
    }

    data class SetItemCompleted(
        val itemId: ShoppingItemId,
        val completed: Boolean,
        override val queuedAt: Instant
    ) : PendingOperation {
        override val key: String get() = "item.complete:${itemId.value}"
    }

    data class RemoveShoppingItem(
        val itemId: ShoppingItemId,
        override val queuedAt: Instant
    ) : PendingOperation {
        override val key: String get() = "item.remove:${itemId.value}"
    }

    data class PostAnnouncement(
        val circleId: CircleId,
        val announcement: Announcement,
        override val queuedAt: Instant
    ) : PendingOperation {
        override val key: String get() = "announcement:${announcement.id.value}"
    }
}

/**
 * The queue itself: durable, ordered, and collapsed by [PendingOperation.key].
 *
 * A queue that grows without bound is its own failure, so [MAX_PENDING] is a real limit
 * and the **oldest** entry is dropped when it is reached — a three-week-old RSVP is less
 * use than today's shopping, and silently keeping everything would eventually mean
 * replaying a month of stale intent at somebody.
 */
interface PlannerOutbox {
    suspend fun pending(): List<PendingOperation>
    suspend fun enqueue(operation: PendingOperation)
    suspend fun remove(key: String)
    suspend fun clear()

    companion object {
        const val MAX_PENDING = 100
    }
}

/** The queue on a build with no backend: nothing is ever pending, because nothing is ever sent. */
object NoPlannerOutbox : PlannerOutbox {
    override suspend fun pending(): List<PendingOperation> = emptyList()
    override suspend fun enqueue(operation: PendingOperation) = Unit
    override suspend fun remove(key: String) = Unit
    override suspend fun clear() = Unit
}
