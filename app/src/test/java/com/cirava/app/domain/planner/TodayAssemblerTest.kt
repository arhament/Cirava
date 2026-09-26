package com.cirava.app.domain.planner

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.MonthDay
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Today, which has to answer "what is happening today?" in a glance (docs/adr/0044).
 *
 * The cases worth testing are the ones that decide whether it is trustworthy: that a
 * recurring gathering appears on the day it actually recurs rather than on the day its
 * series began, that something overdue is not quietly mixed in with things merely due
 * later, that a cancelled gathering disappears, and that the sections stay short enough
 * to read.
 */
class TodayAssemblerTest {

    private val zone: ZoneId = ZoneId.of("Europe/London")
    private val now: Instant = ZonedDateTime.of(2026, 9, 26, 12, 0, 0, 0, zone).toInstant()
    private val circle = CircleId("circle_1")
    private val host = AccountId("acct_host")

    private fun at(hour: Int, day: Int = 26): Instant =
        ZonedDateTime.of(2026, 9, day, hour, 0, 0, 0, zone).toInstant()

    private fun gathering(
        id: String = "g1",
        start: Instant = at(19),
        lengthSeconds: Long = 7_200,
        cancelled: Boolean = false,
        recurrence: Recurrence? = null
    ) = Gathering(
        id = GatheringId(id), circleId = circle, host = host, title = "Dinner",
        window = TimeWindow(start, start.plusSeconds(lengthSeconds), zone),
        lifecycle = if (cancelled) GatheringLifecycle.Cancelled else GatheringLifecycle.Scheduled,
        recurrence = recurrence,
        createdAt = at(9), updatedAt = at(9),
        cancelledAt = if (cancelled) at(10) else null
    )

    private fun view(g: Gathering, myRsvp: Rsvp? = null, occurrences: List<Instant> = emptyList()) =
        GatheringView(g, myRsvp, RsvpSummary(going = 2), occurrences)

    private fun task(
        id: String = "t1",
        dueAt: Instant? = null,
        state: TaskState = TaskState.Open
    ) = Task(
        id = TaskId(id), circleId = circle, creator = host, title = "Take the bins out",
        dueAt = dueAt, state = state,
        completedBy = if (state == TaskState.Completed) host else null,
        completedAt = if (state == TaskState.Completed) at(10) else null,
        createdAt = at(8), updatedAt = at(8)
    )

    @Test
    fun `a gathering under way is separated from one still to come`() {
        val running = gathering("running", start = at(11))
        val evening = gathering("evening", start = at(19))

        val today = TodayAssembler.assemble(now, zone, gatherings = listOf(view(running), view(evening)))

        assertEquals(listOf("running"), today.happeningNow.map { it.gathering.id.value })
        assertEquals(listOf("evening"), today.laterToday.map { it.gathering.id.value })
    }

    @Test
    fun `tomorrow is its own section, and the day after is not shown`() {
        val tomorrow = gathering("tomorrow", start = at(10, day = 27))
        val later = gathering("later", start = at(10, day = 28))

        val today = TodayAssembler.assemble(now, zone, gatherings = listOf(view(tomorrow), view(later)))

        assertEquals(listOf("tomorrow"), today.tomorrow.map { it.gathering.id.value })
        assertTrue(today.laterToday.isEmpty())
    }

    @Test
    fun `a recurring gathering appears on the day it recurs, not the day its series began`() {
        // A weekly series that began in January; today's occurrence is what matters.
        val series = gathering("weekly", start = at(19, day = 1), recurrence = Recurrence(RecurrenceFrequency.Weekly))
        val todaysOccurrence = at(19)

        val today = TodayAssembler.assemble(
            now, zone, gatherings = listOf(view(series, occurrences = listOf(todaysOccurrence)))
        )

        assertEquals(listOf("weekly"), today.laterToday.map { it.gathering.id.value })
        assertEquals(todaysOccurrence, today.laterToday.single().startsAt)
    }

    @Test
    fun `a cancelled gathering is not on Today at all`() {
        val called_off = gathering("off", start = at(19), cancelled = true)

        val today = TodayAssembler.assemble(now, zone, gatherings = listOf(view(called_off)))

        assertTrue(today.laterToday.isEmpty())
        assertTrue(today.happeningNow.isEmpty())
        assertTrue(today.isEmpty)
    }

    @Test
    fun `overdue is kept apart from due later, because they are different messages`() {
        val yesterday = task("late", dueAt = at(10, day = 25))
        val thisEvening = task("soon", dueAt = at(20))

        val today = TodayAssembler.assemble(now, zone, tasks = listOf(yesterday, thisEvening))

        assertEquals(listOf("late"), today.overdue.map { it.id.value })
        assertEquals(listOf("soon"), today.dueToday.map { it.id.value })
    }

    @Test
    fun `a task with no due date is on neither list`() {
        val someday = task("someday", dueAt = null)

        val today = TodayAssembler.assemble(now, zone, tasks = listOf(someday))

        assertTrue("'sometime' is not a deadline", today.overdue.isEmpty())
        assertTrue(today.dueToday.isEmpty())
    }

    @Test
    fun `a completed task is not chased`() {
        val done = task("done", dueAt = at(10, day = 25), state = TaskState.Completed)

        val today = TodayAssembler.assemble(now, zone, tasks = listOf(done))

        assertTrue(today.overdue.isEmpty())
        assertTrue(today.dueToday.isEmpty())
    }

    @Test
    fun `only today's birthdays appear`() {
        fun birthday(id: String, day: MonthDay) = Birthday(
            id = BirthdayId(id), circleId = circle, subject = BirthdaySubject.Person("Someone"),
            day = day, addedBy = host, createdAt = at(8), updatedAt = at(8)
        )
        val todays = birthday("today", MonthDay.of(9, 26))
        val other = birthday("other", MonthDay.of(9, 27))

        val today = TodayAssembler.assemble(now, zone, birthdays = listOf(todays, other))

        assertEquals(listOf("today"), today.birthdays.map { it.id.value })
    }

    @Test
    fun `an expired announcement has stopped being true and is not shown`() {
        fun announcement(id: String, expiresAt: Instant?) =
            Announcement(AnnouncementId(id), circle, host, "Dinner is at 7", postedAt = at(9), expiresAt = expiresAt)
        val live = announcement("live", expiresAt = at(23))
        val gone = announcement("gone", expiresAt = at(10))

        val today = TodayAssembler.assemble(now, zone, announcements = listOf(live, gone))

        assertEquals(listOf("live"), today.announcements.map { it.id.value })
    }

    @Test
    fun `shopping is a count, not a list, because Today is a glance`() {
        fun item(id: String, completed: Boolean) = ShoppingItem(
            id = ShoppingItemId(id), listId = ShoppingListId("list"), name = "Milk",
            completedBy = if (completed) host else null, completedAt = if (completed) at(10) else null,
            addedBy = host, createdAt = at(8), updatedAt = at(8)
        )

        val today = TodayAssembler.assemble(
            now, zone,
            shoppingItems = listOf(item("a", false), item("b", false), item("c", true))
        )

        assertEquals(2, today.unfinishedShopping)
    }

    @Test
    fun `each section stays short enough to read`() {
        val many = (1..12).map { view(gathering("g$it", start = at(13).plusSeconds(it * 60L))) }

        val today = TodayAssembler.assemble(now, zone, gatherings = many)

        assertEquals(TodayAssembler.MAX_PER_SECTION, today.laterToday.size)
    }

    @Test
    fun `an empty day says so, and a day with anything at all does not`() {
        assertTrue(TodayAssembler.assemble(now, zone).isEmpty)
        assertFalse(TodayAssembler.assemble(now, zone, tasks = listOf(task("t", dueAt = at(20)))).isEmpty)
    }

    @Test
    fun `the day is the reader's own, so a late-evening gathering is still today`() {
        // 23:30 local is the next day in UTC; Today must not push it to tomorrow.
        val lateTonight = gathering("late", start = at(23))

        val today = TodayAssembler.assemble(now, zone, gatherings = listOf(view(lateTonight)))

        assertEquals(LocalDate.of(2026, 9, 26), today.date)
        assertEquals(listOf("late"), today.laterToday.map { it.gathering.id.value })
        assertTrue(today.tomorrow.isEmpty())
    }
}
