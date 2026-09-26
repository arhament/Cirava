package com.cirava.app.domain.planner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Recurrence, where calendars quietly go wrong (docs/adr/0044).
 *
 * The cases that matter are not "every Tuesday works" but the ones people only notice
 * months later: a dinner that slips an hour when the clocks change, a rent reminder that
 * walks backwards from the 31st to the 28th and stays there, an occurrence that vanishes
 * because its local time did not exist that morning.
 */
class RecurrenceTest {

    private val london: ZoneId = ZoneId.of("Europe/London")

    private fun seed(local: LocalDateTime, zone: ZoneId = london, allDay: Boolean = false) = TimeWindow(
        startsAt = ZonedDateTime.of(local, zone).toInstant(),
        endsAt = ZonedDateTime.of(local.plusHours(2), zone).toInstant(),
        zone = zone,
        allDay = allDay
    )

    private fun localTimes(starts: List<Instant>, zone: ZoneId = london) =
        starts.map { it.atZone(zone).toLocalDateTime().toString() }

    @Test
    fun `a daily dinner keeps its local time across the spring clock change`() {
        // Europe/London goes forward on 2026-03-29: 01:00 -> 02:00.
        val window = seed(LocalDateTime.of(2026, 3, 27, 19, 0))
        val rule = Recurrence(RecurrenceFrequency.Daily)

        val starts = rule.occurrences(window, window.startsAt, ZonedDateTime.of(LocalDateTime.of(2026, 3, 31, 23, 0), london).toInstant())

        assertEquals(
            listOf("2026-03-27T19:00", "2026-03-28T19:00", "2026-03-29T19:00", "2026-03-30T19:00", "2026-03-31T19:00"),
            localTimes(starts)
        )
        // The wall clock held, which means the instant moved by an hour. That is the point.
        val beforeChange = starts[1]
        val afterChange = starts[2]
        assertEquals(23 * 3600L, java.time.Duration.between(beforeChange, afterChange).seconds)
    }

    @Test
    fun `an occurrence whose local time does not exist is moved forward, not dropped`() {
        // 01:30 does not exist on 2026-03-29 in London; the clocks jump 01:00 -> 02:00.
        val window = seed(LocalDateTime.of(2026, 3, 28, 1, 30))
        val rule = Recurrence(RecurrenceFrequency.Daily)

        val starts = rule.occurrences(window, window.startsAt, ZonedDateTime.of(LocalDateTime.of(2026, 3, 30, 12, 0), london).toInstant())

        assertEquals(3, starts.size)
        // A missing occurrence would be worse than one an hour late.
        assertEquals(listOf("2026-03-28T01:30", "2026-03-29T02:30", "2026-03-30T01:30"), localTimes(starts))
    }

    @Test
    fun `a daily event keeps its local time across the autumn clock change`() {
        // Europe/London goes back on 2026-10-25: 02:00 -> 01:00.
        val window = seed(LocalDateTime.of(2026, 10, 24, 9, 0))
        val rule = Recurrence(RecurrenceFrequency.Daily)

        val starts = rule.occurrences(window, window.startsAt, ZonedDateTime.of(LocalDateTime.of(2026, 10, 26, 23, 0), london).toInstant())

        assertEquals(listOf("2026-10-24T09:00", "2026-10-25T09:00", "2026-10-26T09:00"), localTimes(starts))
        assertEquals(25 * 3600L, java.time.Duration.between(starts[0], starts[1]).seconds)
    }

    @Test
    fun `a monthly series on the 31st does not walk backwards after February`() {
        val window = seed(LocalDateTime.of(2026, 1, 31, 10, 0))
        val rule = Recurrence(RecurrenceFrequency.Monthly)

        val starts = rule.occurrences(window, window.startsAt, ZonedDateTime.of(LocalDateTime.of(2026, 5, 1, 0, 0), london).toInstant())

        // February clamps to the 28th, and March returns to the 31st. Chaining from the previous
        // occurrence would have pinned every later month to the 28th for good.
        assertEquals(
            listOf("2026-01-31T10:00", "2026-02-28T10:00", "2026-03-31T10:00", "2026-04-30T10:00"),
            localTimes(starts)
        )
    }

    @Test
    fun `a weekly series on chosen days produces those days in order`() {
        // 2026-01-05 is a Monday.
        val window = seed(LocalDateTime.of(2026, 1, 5, 18, 30))
        val rule = Recurrence(RecurrenceFrequency.Weekly, byWeekday = setOf(DayOfWeek.MONDAY, DayOfWeek.THURSDAY))

        val starts = rule.occurrences(window, window.startsAt, ZonedDateTime.of(LocalDateTime.of(2026, 1, 19, 0, 0), london).toInstant())

        assertEquals(
            listOf("2026-01-05T18:30", "2026-01-08T18:30", "2026-01-12T18:30", "2026-01-15T18:30"),
            localTimes(starts)
        )
    }

    @Test
    fun `a fortnightly series skips the weeks between`() {
        val window = seed(LocalDateTime.of(2026, 1, 5, 18, 30))
        val rule = Recurrence(RecurrenceFrequency.Weekly, interval = 2)

        val starts = rule.occurrences(window, window.startsAt, ZonedDateTime.of(LocalDateTime.of(2026, 2, 10, 0, 0), london).toInstant())

        assertEquals(listOf("2026-01-05T18:30", "2026-01-19T18:30", "2026-02-02T18:30"), localTimes(starts))
    }

    @Test
    fun `a count bounds the series, including its first occurrence`() {
        val window = seed(LocalDateTime.of(2026, 1, 5, 9, 0))
        val rule = Recurrence(RecurrenceFrequency.Daily, count = 3)

        val starts = rule.occurrences(window, window.startsAt, ZonedDateTime.of(LocalDateTime.of(2026, 2, 1, 0, 0), london).toInstant())

        assertEquals(3, starts.size)
        assertEquals("2026-01-07T09:00", localTimes(starts).last())
    }

    @Test
    fun `an until date bounds the series and includes an occurrence exactly on it`() {
        val window = seed(LocalDateTime.of(2026, 1, 5, 9, 0))
        val last = ZonedDateTime.of(LocalDateTime.of(2026, 1, 8, 9, 0), london).toInstant()
        val rule = Recurrence(RecurrenceFrequency.Daily, until = last)

        val starts = rule.occurrences(window, window.startsAt, ZonedDateTime.of(LocalDateTime.of(2026, 2, 1, 0, 0), london).toInstant())

        assertEquals(4, starts.size)
        assertEquals(last, starts.last())
    }

    @Test
    fun `a window asks only for what it needs`() {
        val window = seed(LocalDateTime.of(2026, 1, 1, 9, 0))
        val rule = Recurrence(RecurrenceFrequency.Daily)
        val from = ZonedDateTime.of(LocalDateTime.of(2026, 3, 1, 0, 0), london).toInstant()
        val to = ZonedDateTime.of(LocalDateTime.of(2026, 3, 4, 23, 0), london).toInstant()

        val starts = rule.occurrences(window, from, to)

        // An open-ended daily series since January yields four days, not seventy.
        assertEquals(listOf("2026-03-01T09:00", "2026-03-02T09:00", "2026-03-03T09:00", "2026-03-04T09:00"), localTimes(starts))
    }

    @Test
    fun `a series never yields more than its cap`() {
        val window = seed(LocalDateTime.of(2026, 1, 1, 9, 0))
        val rule = Recurrence(RecurrenceFrequency.Daily)
        val to = ZonedDateTime.of(LocalDateTime.of(2030, 1, 1, 0, 0), london).toInstant()

        val starts = rule.occurrences(window, window.startsAt, to, cap = 10)

        assertEquals(10, starts.size)
    }

    @Test
    fun `a cancelled occurrence disappears and the rest of the series stands`() {
        val window = seed(LocalDateTime.of(2026, 1, 5, 9, 0))
        val rule = Recurrence(RecurrenceFrequency.Daily, count = 4)
        val second = ZonedDateTime.of(LocalDateTime.of(2026, 1, 6, 9, 0), london).toInstant()

        val starts = RecurrenceSchedule.expand(
            window, rule,
            exceptions = listOf(RecurrenceException(GatheringId("g1"), second, cancelled = true)),
            from = window.startsAt,
            to = ZonedDateTime.of(LocalDateTime.of(2026, 2, 1, 0, 0), london).toInstant()
        )

        assertEquals(listOf("2026-01-05T09:00", "2026-01-07T09:00", "2026-01-08T09:00"), localTimes(starts))
    }

    @Test
    fun `a moved occurrence appears at its new time and nowhere else`() {
        val window = seed(LocalDateTime.of(2026, 1, 5, 9, 0))
        val rule = Recurrence(RecurrenceFrequency.Daily, count = 3)
        val second = ZonedDateTime.of(LocalDateTime.of(2026, 1, 6, 9, 0), london).toInstant()
        val movedTo = seed(LocalDateTime.of(2026, 1, 6, 20, 0))

        val starts = RecurrenceSchedule.expand(
            window, rule,
            exceptions = listOf(RecurrenceException(GatheringId("g1"), second, movedTo = movedTo)),
            from = window.startsAt,
            to = ZonedDateTime.of(LocalDateTime.of(2026, 2, 1, 0, 0), london).toInstant()
        )

        assertEquals(listOf("2026-01-05T09:00", "2026-01-06T20:00", "2026-01-07T09:00"), localTimes(starts))
    }

    @Test
    fun `a one-off gathering yields itself, and only inside the window`() {
        val window = seed(LocalDateTime.of(2026, 1, 5, 9, 0))

        val inside = RecurrenceSchedule.expand(window, null, from = window.startsAt.minusSeconds(60), to = window.startsAt.plusSeconds(60))
        val outside = RecurrenceSchedule.expand(window, null, from = window.startsAt.plusSeconds(3_600), to = window.startsAt.plusSeconds(7_200))

        assertEquals(listOf(window.startsAt), inside)
        assertTrue(outside.isEmpty())
    }

    @Test
    fun `a recurrence cannot end two ways at once`() {
        val boom = runCatching {
            Recurrence(RecurrenceFrequency.Daily, until = Instant.parse("2026-02-01T00:00:00Z"), count = 5)
        }
        assertTrue("two disagreeing ends must be refused", boom.isFailure)
    }

    @Test
    fun `weekdays only mean something for a weekly series`() {
        val boom = runCatching { Recurrence(RecurrenceFrequency.Monthly, byWeekday = setOf(DayOfWeek.FRIDAY)) }
        assertTrue(boom.isFailure)
    }

    @Test
    fun `an unbounded series has no last occurrence, and a bounded one does`() {
        val window = seed(LocalDateTime.of(2026, 1, 5, 9, 0))

        assertEquals(null, Recurrence(RecurrenceFrequency.Daily).lastStart(window))
        val bounded = Recurrence(RecurrenceFrequency.Daily, count = 3).lastStart(window)
        assertEquals("2026-01-07T09:00", localTimes(listOfNotNull(bounded)).single())
    }

    @Test
    fun `a window that ends before it begins yields nothing rather than throwing`() {
        val window = seed(LocalDateTime.of(2026, 1, 5, 9, 0))
        val rule = Recurrence(RecurrenceFrequency.Daily)

        assertFalse(rule.occurrences(window, window.startsAt.plusSeconds(600), window.startsAt).isNotEmpty())
    }
}
