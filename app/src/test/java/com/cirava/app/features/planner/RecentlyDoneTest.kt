package com.cirava.app.features.planner

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.planner.Task
import com.cirava.app.domain.planner.TaskId
import com.cirava.app.domain.planner.TaskState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/** A ticked task stays on screen, ticked, so an accidental tick can be taken back. */
class RecentlyDoneTest {

    private val now = Instant.parse("2026-11-23T16:00:00Z")
    private val me = AccountId("me")
    private fun task(id: String) = Task(TaskId(id), CircleId("c"), me, "Task $id", createdAt = now, updatedAt = now)

    @Test
    fun `ticking keeps the task, ticked, and unticking lets it go`() {
        val open = PlannerUi(tasks = listOf(task("a"), task("b")))
        val ticked = RecentlyDone.after(open, TaskId("a"), completed = true, me = me, now = now)
        assertEquals(listOf("a"), ticked.map { it.id.value })
        assertEquals(TaskState.Completed, ticked.single().state)

        // The server's next answer no longer lists it; the screen still does, under "Done just now".
        val afterRefresh = open.copy(tasks = listOf(task("b")), recentlyDone = ticked)
        assertEquals(listOf("a"), RecentlyDone.shown(afterRefresh).map { it.id.value })

        // Unticking it reopens it: it leaves this list and comes back in the open one.
        val unticked = RecentlyDone.after(afterRefresh, TaskId("a"), completed = false, me = me, now = now)
        assertTrue(unticked.isEmpty())
    }

    @Test
    fun `only the last few are kept, newest first, and a task back in the open list is not shown twice`() {
        var ui = PlannerUi(tasks = (1..7).map { task("t$it") })
        for (i in 1..7) ui = ui.copy(recentlyDone = RecentlyDone.after(ui, TaskId("t$i"), true, me, now))
        assertEquals(listOf("t7", "t6", "t5", "t4", "t3"), ui.recentlyDone.map { it.id.value })
        assertEquals("all still open on the server", emptyList<String>(), RecentlyDone.shown(ui).map { it.id.value })
    }
}
