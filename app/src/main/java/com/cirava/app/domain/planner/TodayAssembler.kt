package com.cirava.app.domain.planner

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** One line on Today: a gathering at a time, with this person's own answer if they were asked. */
data class TodayGathering(
    val gathering: Gathering,
    val startsAt: Instant,
    val myRsvp: Rsvp?,
    val summary: RsvpSummary
)

/**
 * Everything Today shows, already decided.
 *
 * Deliberately capped per section. Today exists to be read at a glance; a screen that lists
 * forty tasks has stopped answering "what is happening today?" and started being an
 * inventory, which is what the other tabs are for.
 */
data class TodayView(
    val date: LocalDate,
    val happeningNow: List<TodayGathering> = emptyList(),
    val laterToday: List<TodayGathering> = emptyList(),
    val tomorrow: List<TodayGathering> = emptyList(),
    val dueToday: List<Task> = emptyList(),
    val overdue: List<Task> = emptyList(),
    val birthdays: List<Birthday> = emptyList(),
    val announcements: List<Announcement> = emptyList(),
    val unfinishedShopping: Int = 0
) {
    /** True when there is genuinely nothing to show, so the screen can say so plainly. */
    val isEmpty: Boolean
        get() = happeningNow.isEmpty() && laterToday.isEmpty() && tomorrow.isEmpty() &&
            dueToday.isEmpty() && overdue.isEmpty() && birthdays.isEmpty() &&
            announcements.isEmpty() && unfinishedShopping == 0
}

/**
 * Builds Today from what has already been fetched (docs/adr/0044).
 *
 * Pure, and takes `now` as an argument, so every case below is a unit test rather than a
 * thing to check by hand on a device at midnight.
 *
 * It does **no** fetching of its own. Today is assembled from the same windowed reads the
 * calendar already made; a screen that issued its own queries would be the thing that
 * quietly makes opening the app expensive.
 */
object TodayAssembler {

    /** How many of each kind Today will show before it stops being a glance. */
    const val MAX_PER_SECTION = 5

    fun assemble(
        now: Instant,
        zone: ZoneId,
        gatherings: List<GatheringView> = emptyList(),
        tasks: List<Task> = emptyList(),
        birthdays: List<Birthday> = emptyList(),
        announcements: List<Announcement> = emptyList(),
        shoppingItems: List<ShoppingItem> = emptyList()
    ): TodayView {
        val today = now.atZone(zone).toLocalDate()
        val tomorrow = today.plusDays(1)

        // A recurring gathering contributes each of its occurrences, so "every Tuesday" shows up
        // on the Tuesday rather than only on the date the series happened to start.
        val lines = gatherings.flatMap { view ->
            val starts = view.occurrences.ifEmpty { listOf(view.gathering.window.startsAt) }
            starts.map { TodayGathering(view.gathering, it, view.myRsvp, view.summary) }
        }.filterNot { it.gathering.isCancelled }

        val happening = lines.filter { it.gathering.window.copy(startsAt = it.startsAt, endsAt = endFor(it)).isHappeningAt(now) }
        val later = lines.filter { it.startsAt.isAfter(now) && it.startsAt.atZone(zone).toLocalDate() == today }
        val next = lines.filter { it.startsAt.atZone(zone).toLocalDate() == tomorrow }

        return TodayView(
            date = today,
            happeningNow = happening.sortedBy { it.startsAt }.take(MAX_PER_SECTION),
            laterToday = later.sortedBy { it.startsAt }.take(MAX_PER_SECTION),
            tomorrow = next.sortedBy { it.startsAt }.take(MAX_PER_SECTION),
            // Overdue first and separately: a thing that was due yesterday is a different
            // message from a thing due this evening, and merging them hides the one that matters.
            overdue = tasks.filter { it.isOverdueAt(now) }.sortedBy { it.dueAt }.take(MAX_PER_SECTION),
            dueToday = tasks.filter { task ->
                val due = task.dueAt ?: return@filter false
                task.state == TaskState.Open && !task.isOverdueAt(now) && due.atZone(zone).toLocalDate() == today
            }.sortedBy { it.dueAt }.take(MAX_PER_SECTION),
            birthdays = birthdays.filter { it.nextOccurrence(today) == today }.take(MAX_PER_SECTION),
            announcements = announcements.filter { it.isVisibleAt(now) }.sortedByDescending { it.postedAt }.take(MAX_PER_SECTION),
            unfinishedShopping = shoppingItems.count { !it.isCompleted }
        )
    }

    /** A recurring occurrence keeps the series' length, so "happening now" means the same for each. */
    private fun endFor(line: TodayGathering): Instant? =
        line.gathering.window.duration()?.let { line.startsAt.plus(it) }
}
