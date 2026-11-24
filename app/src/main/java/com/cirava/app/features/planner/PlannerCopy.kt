package com.cirava.app.features.planner

import com.cirava.app.core.text.raw
import com.cirava.app.core.text.plural
import com.cirava.app.core.text.res
import com.cirava.app.core.text.UiText
import com.cirava.app.R
import com.cirava.app.domain.planner.ArrivalState
import com.cirava.app.domain.planner.AttendeeArrival
import com.cirava.app.domain.planner.GatheringPhase
import com.cirava.app.domain.planner.Rsvp
import com.cirava.app.domain.planner.RsvpSummary
import com.cirava.app.domain.planner.TimeWindow
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/**
 * Every word the planner shows (docs/adr/0044).
 *
 * Gathered here so the wording can be read as a whole rather than hunted through
 * composables, and so none of it states something Cirava cannot stand behind. Dates and
 * times are formatted by the platform in the reader's own locale and 12/24-hour
 * preference — never assembled by hand — and always in the **gathering's** zone, so an
 * event arranged in Lahore still reads as 7pm to someone looking from London.
 */
object PlannerCopy {

    val NO_BACKEND: UiText = res(R.string.planner_copy_no_backend_the_planner_is_shared_with)
    val OFFLINE: UiText = res(R.string.planner_copy_offline_you_re_offline_this_is)
    /** A change that was not kept: never the sentence above, which promises that it was (2026-11-24). */
    val OFFLINE_NOT_SAVED: UiText = res(R.string.planner_copy_offline_not_saved)
    /** A read that did not complete: nothing of the reader's is waiting. */
    val OFFLINE_READING: UiText = res(R.string.planner_copy_offline_reading)
    /** Something kept while offline that the server has now refused: it is gone, and says so. */
    val REFUSED_LATER: UiText = res(R.string.planner_copy_refused_later)
    val NOT_ALLOWED: UiText = res(R.string.planner_copy_not_allowed_you_can_t_do_that)
    val GONE: UiText = res(R.string.planner_copy_gone_that_isn_t_here_any)
    val CONFLICT: UiText = res(R.string.planner_copy_conflict_somebody_else_changed_this_while)
    val REJECTED: UiText = res(R.string.planner_copy_rejected_cirava_couldn_t_accept_that)
    val UNAVAILABLE: UiText = res(R.string.planner_copy_unavailable_cirava_couldn_t_reach_the)
    val INVALID_GATHERING: UiText = res(R.string.planner_copy_invalid_gathering_a_gathering_needs_a_name)
    val INVALID_TASK: UiText = res(R.string.planner_copy_invalid_task_a_task_needs_a_name)
    val INVALID_LIST: UiText = res(R.string.planner_copy_invalid_list_a_list_needs_a_name)
    val INVALID_ITEM: UiText = res(R.string.planner_copy_invalid_item_an_item_needs_a_name)
    val INVALID_BIRTHDAY: UiText = res(R.string.planner_copy_invalid_birthday_a_birthday_needs_a_name)
    val INVALID_ANNOUNCEMENT: UiText = res(R.string.planner_copy_invalid_announcement_an_announcement_needs_something_to)

    val EMPTY_TODAY_TITLE: UiText = res(R.string.planner_copy_empty_today_title_nothing_planned_today)
    val EMPTY_TODAY_BODY: UiText = res(R.string.planner_copy_empty_today_body_gatherings_tasks_and_reminders_for)
    val NO_CIRCLE_TITLE: UiText = res(R.string.planner_copy_no_circle_title_no_circle_yet)
    val NO_CIRCLE_BODY: UiText = res(R.string.planner_copy_no_circle_body_the_planner_belongs_to_a)

    private val time = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)
    private val dayAndTime = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
    private val dayOnly = DateTimeFormatter.ofLocalizedDate(FormatStyle.FULL)
    private val monthOnly = DateTimeFormatter.ofPattern("LLLL yyyy")

    /** A gathering's own zone decides what "7pm" means, not the reader's. The phone's clock decides how it is written. */
    fun timeOf(instant: Instant, zone: ZoneId): String =
        (if (com.cirava.app.core.design.component.PhoneClock.is24Hour == null) time else com.cirava.app.core.design.component.PhoneClock.timeFormatter())
            .format(instant.atZone(zone))

    fun dateAndTimeOf(instant: Instant, zone: ZoneId): String =
        (if (com.cirava.app.core.design.component.PhoneClock.is24Hour == null) dayAndTime else com.cirava.app.core.design.component.PhoneClock.dateAndTimeFormatter())
            .format(instant.atZone(zone))

    fun dayOf(date: LocalDate): String = dayOnly.format(date)

    fun monthOf(date: LocalDate): String = monthOnly.format(date)

    /**
     * When a gathering is, said the way a person would. An all-day gathering has no time to
     * give, so it does not pretend to one.
     */
    fun whenIs(window: TimeWindow, startsAt: Instant = window.startsAt): UiText {
        if (window.allDay) return res(R.string.planner_copy_all_day)
        val start = timeOf(startsAt, window.zone)
        val end = window.duration()?.let { timeOf(startsAt.plus(it), window.zone) }
        return if (end == null) start.raw() else res(R.string.planner_copy_time_range, start, end)
    }

    /** Named so a reader can tell "arranged elsewhere" from a mistake. */
    fun zoneNote(window: TimeWindow, readerZone: ZoneId): UiText? =
        if (window.zone == readerZone || window.allDay) null
        else res(R.string.planner_copy_times_shown_in, window.zone.getDisplayName(java.time.format.TextStyle.SHORT, Locale.getDefault()))

    fun phase(phase: GatheringPhase): UiText = when (phase) {
        GatheringPhase.Upcoming -> res(R.string.planner_copy_phase_upcoming)
        GatheringPhase.Happening -> res(R.string.planner_copy_phase_happening)
        GatheringPhase.Finished -> res(R.string.planner_copy_phase_finished)
        GatheringPhase.Cancelled -> res(R.string.planner_copy_phase_cancelled)
    }

    fun rsvp(answer: Rsvp?): UiText = when (answer) {
        Rsvp.Going -> res(R.string.planner_copy_rsvp_going)
        Rsvp.Maybe -> res(R.string.planner_copy_rsvp_maybe)
        Rsvp.Declined -> res(R.string.planner_copy_rsvp_declined)
        Rsvp.Pending -> res(R.string.planner_copy_rsvp_pending)
        // Null is not "no answer": they were never asked, and the screen must not imply otherwise.
        null -> res(R.string.planner_copy_rsvp_null)
    }

    /** The host's headcount. Zeroes are left out so the line stays readable. */
    fun summary(summary: RsvpSummary): UiText {
        if (summary.invited == 0) return res(R.string.planner_copy_nobody_invited)
        return UiText.Join(buildList {
            if (summary.going > 0) add(plural(R.plurals.planner_copy_summary_going, summary.going, summary.going))
            if (summary.maybe > 0) add(plural(R.plurals.planner_copy_summary_maybe, summary.maybe, summary.maybe))
            if (summary.declined > 0) add(plural(R.plurals.planner_copy_summary_declined, summary.declined, summary.declined))
            if (summary.pending > 0) add(plural(R.plurals.planner_copy_summary_pending, summary.pending, summary.pending))
        }, R.string.list_separator_dot)
    }

    /**
     * How an attendee's journey reads. None of these implies lateness, and none of them
     * treats a gap in knowledge as a decision the person made.
     */
    fun arrival(state: ArrivalState): UiText = when (state) {
        ArrivalState.NotStarted -> res(R.string.planner_copy_arrival_not_started)
        ArrivalState.EnRoute -> res(R.string.planner_copy_arrival_en_route)
        ArrivalState.Arrived -> res(R.string.planner_copy_arrival_arrived)
        ArrivalState.NotSharing -> res(R.string.planner_copy_arrival_not_sharing)
        ArrivalState.Unavailable -> res(R.string.planner_copy_arrival_unavailable)
    }

    /**
     * One attendee's journey, with the arrival time where there is one (docs/adr/0044).
     *
     * The time is only ever attached to [ArrivalState.EnRoute], and the domain guarantees
     * that is the only state carrying one — so this reads the ETA rather than deciding
     * whether there ought to be one. "About" is not hedging: an ETA is an estimate, and a
     * product that prints a precise minute invites a family to treat it as a promise.
     */
    fun arrivalLine(line: AttendeeArrival, zone: ZoneId): UiText {
        val eta = line.eta ?: return arrival(line.state)
        return res(R.string.planner_copy_arrival_about, arrival(line.state), timeOf(eta.arrivalAt, zone))
    }

    fun sync(state: SyncState): UiText? = when (state) {
        SyncState.Saved -> null
        SyncState.Saving -> res(R.string.planner_copy_sync_saving)
        SyncState.WaitingToSync -> res(R.string.planner_copy_sync_waiting_to_sync)
        SyncState.Failed -> res(R.string.planner_copy_sync_failed)
    }

    fun tasksDue(count: Int): UiText = plural(R.plurals.planner_copy_tasks_due_today, count, count)

    fun shopping(count: Int): UiText = plural(R.plurals.planner_copy_things_to_buy, count, count)
}
