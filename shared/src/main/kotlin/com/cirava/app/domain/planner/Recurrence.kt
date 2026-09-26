package com.cirava.app.domain.planner

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

enum class RecurrenceFrequency {
    Daily,
    Weekly,
    Monthly
}

/**
 * How a gathering repeats (docs/adr/0044).
 *
 * Three deliberate choices:
 *
 * - **It is a rule, not rows.** Occurrences are computed on read inside a bounded window
 *   ([Recurrence.occurrences]); a weekly gathering with no end does not become ten
 *   thousand database rows, and changing the series does not require rewriting them.
 * - **It is typed, not a string.** There is no RRULE text and no parser: a fragile parser
 *   is a permanent source of silent, wrong dates, and nothing here needs the parts of
 *   RRULE that make it hard.
 * - **It is bounded by [until] or [count], or it is open.** Both together is refused,
 *   because two disagreeing answers to "when does this stop" is a bug waiting to happen.
 */
data class Recurrence(
    val freq: RecurrenceFrequency,
    /** Every n-th day/week/month. 1 means every one. */
    val interval: Int = 1,
    /** For [RecurrenceFrequency.Weekly]: which days. Empty means "the day the series started". */
    val byWeekday: Set<DayOfWeek> = emptySet(),
    /** The last moment an occurrence may start. Exclusive of nothing: an occurrence exactly at [until] counts. */
    val until: Instant? = null,
    /** How many occurrences in total, including the first. */
    val count: Int? = null
) {
    init {
        require(interval in 1..MAX_INTERVAL) { "a recurrence interval is 1 to $MAX_INTERVAL" }
        require(until == null || count == null) { "a recurrence ends by date or by count, never both" }
        require(count == null || count in 1..MAX_COUNT) { "a recurrence count is 1 to $MAX_COUNT" }
        require(byWeekday.isEmpty() || freq == RecurrenceFrequency.Weekly) {
            "weekdays only mean something for a weekly recurrence"
        }
    }

    /**
     * The start instants of every occurrence that begins within `[from, to]`, in order.
     *
     * The walk happens in **local time in the series' own zone**, then converts back, so
     * a 7 pm dinner stays at 7 pm across a daylight-saving boundary instead of sliding to
     * 6 or 8. A local time that does not exist on a spring-forward day (02:30 where the
     * clocks jump 02:00 → 03:00) is resolved by `ZonedDateTime.of`, which moves it forward
     * by the gap rather than dropping the occurrence — a missing dinner is worse than one
     * an hour late.
     *
     * [cap] bounds the work regardless of how wide a window a caller asks for.
     */
    fun occurrences(seed: TimeWindow, from: Instant, to: Instant, cap: Int = MAX_OCCURRENCES_PER_QUERY): List<Instant> {
        if (to.isBefore(from)) return emptyList()
        val zone = seed.zone
        val first = seed.start()
        val time = first.toLocalTime()
        val out = ArrayList<Instant>()
        var produced = 0

        for (date in candidateDates(first.toLocalDate(), zone, from, to)) {
            val at = ZonedDateTime.of(date, time, zone).toInstant()
            if (at.isBefore(seed.startsAt)) continue
            if (until != null && at.isAfter(until)) break
            produced++
            if (count != null && produced > count) break
            if (at.isAfter(to)) break
            if (!at.isBefore(from)) {
                out += at
                if (out.size >= cap) break
            }
        }
        return out
    }

    /**
     * Candidate local dates from the series' first date onward, lazily, so an open-ended
     * series costs only the window asked for. Bounded by [MAX_STEPS] so a pathological
     * interval cannot spin.
     */
    private fun candidateDates(first: LocalDate, zone: ZoneId, from: Instant, to: Instant): Sequence<LocalDate> {
        val lastDate = to.atZone(zone).toLocalDate()
        return when (freq) {
            RecurrenceFrequency.Daily -> generateSequence(0L) { it + 1 }.map { first.plusDays(it * interval) }
            // Computed from the **seed** every time, never from the previous occurrence. Chaining
            // would drift: a series on the 31st clamps to the 28th in February and, from there,
            // to the 28th of every month afterwards — quietly moving the date for good.
            RecurrenceFrequency.Monthly -> generateSequence(0L) { it + 1 }.map { first.plusMonths(it * interval) }
            RecurrenceFrequency.Weekly -> weeklyDates(first, lastDate)
        }.takeWhile { !it.isAfter(lastDate) }.take(MAX_STEPS)
    }

    private fun weeklyDates(first: LocalDate, lastDate: LocalDate): Sequence<LocalDate> {
        val days = byWeekday.ifEmpty { setOf(first.dayOfWeek) }.sortedBy { it.value }
        // Walk week blocks from the series' own week, emitting the chosen days in order.
        val weekStart = first.minusDays((first.dayOfWeek.value - 1).toLong())
        return generateSequence(weekStart) { it.plusWeeks(interval.toLong()) }
            .takeWhile { !it.isAfter(lastDate) }
            .flatMap { start -> days.asSequence().map { day -> start.plusDays((day.value - 1).toLong()) } }
            .filter { !it.isBefore(first) }
    }

    /** The last occurrence, where the series is bounded; null when it runs forever. */
    fun lastStart(seed: TimeWindow): Instant? {
        if (until == null && count == null) return null
        val horizon = until ?: seed.startsAt.plusSeconds(HORIZON_SECONDS)
        return occurrences(seed, seed.startsAt, horizon, cap = count ?: MAX_OCCURRENCES_PER_QUERY).lastOrNull()
    }

    companion object {
        const val MAX_INTERVAL = 52
        const val MAX_COUNT = 500
        const val MAX_OCCURRENCES_PER_QUERY = 400
        private const val MAX_STEPS = 2_000
        private const val HORIZON_SECONDS = 10L * 365 * 24 * 60 * 60
    }
}

/**
 * One occurrence that departs from its series: moved, or called off on its own.
 *
 * This is what makes "this occurrence" editable without rewriting the series or
 * materialising every other date. [originalStart] identifies which occurrence is meant —
 * it is the instant the rule would have produced, so an exception survives the series
 * being edited around it.
 */
data class RecurrenceException(
    val gatheringId: GatheringId,
    val originalStart: Instant,
    /** Null when this occurrence is cancelled outright rather than moved. */
    val movedTo: TimeWindow? = null,
    val cancelled: Boolean = false
) {
    init {
        require(cancelled || movedTo != null) { "an exception either cancels an occurrence or moves it" }
        require(!(cancelled && movedTo != null)) { "a cancelled occurrence is not also moved" }
    }
}

/** What an edit to a recurring gathering is meant to touch (docs/adr/0044). */
enum class RecurrenceEditScope {
    /** Only the occurrence the person opened. Becomes a [RecurrenceException]. */
    ThisOccurrence,

    /** This one and everything after it. Ends the old series and starts a new one. */
    ThisAndFuture,

    /** Every occurrence, past and future. */
    EntireSeries
}

/**
 * Applies a series' exceptions to a list of computed starts.
 *
 * Kept separate from [Recurrence.occurrences] so the rule stays pure arithmetic and the
 * overrides stay data: a cancelled occurrence disappears, a moved one appears at its new
 * time, and the order stays chronological so a calendar can render it directly.
 */
object RecurrenceSchedule {

    fun expand(
        seed: TimeWindow,
        recurrence: Recurrence?,
        exceptions: Collection<RecurrenceException> = emptyList(),
        from: Instant,
        to: Instant
    ): List<Instant> {
        val base = recurrence?.occurrences(seed, from, to)
            ?: listOfNotNull(seed.startsAt.takeIf { !it.isBefore(from) && !it.isAfter(to) })
        if (exceptions.isEmpty()) return base

        val byOriginal = exceptions.associateBy { it.originalStart }
        val out = ArrayList<Instant>(base.size)
        for (start in base) {
            val exception = byOriginal[start]
            when {
                exception == null -> out += start
                exception.cancelled -> Unit
                else -> exception.movedTo?.startsAt?.let { if (!it.isBefore(from) && !it.isAfter(to)) out += it }
            }
        }
        // A moved occurrence can land inside the window from a base start outside it.
        for (exception in exceptions) {
            val moved = exception.movedTo?.startsAt ?: continue
            if (exception.originalStart in base) continue
            if (!moved.isBefore(from) && !moved.isAfter(to)) out += moved
        }
        return out.distinct().sorted()
    }
}
