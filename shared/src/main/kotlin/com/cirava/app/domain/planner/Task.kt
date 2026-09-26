package com.cirava.app.domain.planner

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import java.time.Instant

@JvmInline
value class TaskId(val value: String) {
    init {
        require(value.isNotBlank()) { "TaskId must not be blank" }
    }
}

/**
 * Who a task belongs to.
 *
 * [WholeCircle] is a first-class answer rather than "assigned to nobody": "someone take
 * the bins out" is a real request, and it is not the same as a task that has simply not
 * been handed to anyone yet ([Unassigned]).
 */
sealed interface Assignment {
    data object Unassigned : Assignment
    data class Member(val accountId: AccountId) : Assignment
    data object WholeCircle : Assignment

    /** Whether [account] is being asked, which is what decides a notification. */
    fun concerns(account: AccountId): Boolean = when (this) {
        is Member -> accountId == account
        WholeCircle -> true
        Unassigned -> false
    }
}

/**
 * What a task durably *is*. Overdue is deliberately absent: it is a comparison between a
 * due date and the clock ([Task.isOverdueAt]), and storing it would mean a row that is
 * wrong until something remembers to update it.
 */
enum class TaskState {
    Open,
    Completed,
    Cancelled;

    val isTerminal: Boolean get() = this != Open
}

/**
 * One thing a circle has to get done (docs/adr/0044).
 *
 * Completion carries **who** finished it as well as when, because in a family the useful
 * question is usually "has someone done it?" followed immediately by "who?".
 */
data class Task(
    val id: TaskId,
    val circleId: CircleId,
    val creator: AccountId,
    val title: String,
    val notes: String? = null,
    val assignment: Assignment = Assignment.Unassigned,
    val dueAt: Instant? = null,
    val state: TaskState = TaskState.Open,
    val completedBy: AccountId? = null,
    val completedAt: Instant? = null,
    /** The gathering this is for, where there is one: "bring the cake" belongs to the party. */
    val gatheringId: GatheringId? = null,
    val createdAt: Instant,
    val updatedAt: Instant
) {
    init {
        require(title.isNotBlank() && title.length <= MAX_TITLE_LENGTH) {
            "a task title is 1 to $MAX_TITLE_LENGTH characters"
        }
        require(notes == null || notes.length <= MAX_NOTES_LENGTH) { "task notes too long" }
        require((state == TaskState.Completed) == (completedAt != null)) {
            "completedAt accompanies Completed and nothing else"
        }
        require((completedAt == null) == (completedBy == null)) {
            "a completion records both who and when, or neither"
        }
        require(!updatedAt.isBefore(createdAt)) { "a task cannot be updated before it was created" }
    }

    /**
     * Derived, never stored. A task with no due date is never overdue — an open-ended
     * "sometime" is not a failure.
     */
    fun isOverdueAt(now: Instant): Boolean =
        state == TaskState.Open && dueAt != null && now.isAfter(dueAt)

    /**
     * Marks the task done.
     *
     * **Idempotent on purpose.** Two people tapping the same checkbox at once is the
     * normal case in a family, not a race to be resolved: the first completion stands and
     * the second is a no-op, so nobody's tap "undoes" the other's.
     */
    fun complete(by: AccountId, at: Instant): Task =
        if (state == TaskState.Completed) this
        else copy(state = TaskState.Completed, completedBy = by, completedAt = at, updatedAt = at)

    /** Reopens a completed task, clearing the completion so it cannot linger misleadingly. */
    fun reopen(at: Instant): Task =
        if (state != TaskState.Completed) this
        else copy(state = TaskState.Open, completedBy = null, completedAt = null, updatedAt = at)

    override fun toString(): String =
        "Task(id=${id.value}, circleId=${circleId.value}, state=$state, due=${dueAt != null})"

    companion object {
        const val MAX_TITLE_LENGTH = 140
        const val MAX_NOTES_LENGTH = 2_000
    }
}
