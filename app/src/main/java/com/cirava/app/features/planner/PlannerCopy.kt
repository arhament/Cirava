package com.cirava.app.features.planner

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

    const val NO_BACKEND = "The planner is shared with your circle, so it needs the Cirava service. It isn't available on this build."
    const val OFFLINE = "You're offline. This is saved on your phone and will sync when you're back."
    const val NOT_ALLOWED = "You can't do that in this circle."
    const val GONE = "That isn't here any more."
    const val CONFLICT = "Somebody else changed this while you were editing. Open it again to see their version."
    const val REJECTED = "Cirava couldn't accept that. Check the details and try again."
    const val UNAVAILABLE = "Cirava couldn't reach the service. Nothing was changed."
    const val INVALID_GATHERING = "A gathering needs a name and a time that ends after it starts."
    const val INVALID_TASK = "A task needs a name."
    const val INVALID_LIST = "A list needs a name."
    const val INVALID_ITEM = "An item needs a name."
    const val INVALID_BIRTHDAY = "A birthday needs a name and a real date."
    const val INVALID_ANNOUNCEMENT = "An announcement needs something to say."

    const val EMPTY_TODAY_TITLE = "Nothing planned today"
    const val EMPTY_TODAY_BODY = "Gatherings, tasks and reminders for your circle show up here."
    const val NO_CIRCLE_TITLE = "No circle yet"
    const val NO_CIRCLE_BODY = "The planner belongs to a circle. Create or join one to start planning together."

    private val time = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)
    private val dayAndTime = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
    private val dayOnly = DateTimeFormatter.ofLocalizedDate(FormatStyle.FULL)
    private val monthOnly = DateTimeFormatter.ofPattern("LLLL yyyy")

    /** A gathering's own zone decides what "7pm" means, not the reader's. */
    fun timeOf(instant: Instant, zone: ZoneId): String = time.format(instant.atZone(zone))

    fun dateAndTimeOf(instant: Instant, zone: ZoneId): String = dayAndTime.format(instant.atZone(zone))

    fun dayOf(date: LocalDate): String = dayOnly.format(date)

    fun monthOf(date: LocalDate): String = monthOnly.format(date)

    /**
     * When a gathering is, said the way a person would. An all-day gathering has no time to
     * give, so it does not pretend to one.
     */
    fun whenIs(window: TimeWindow, startsAt: Instant = window.startsAt): String {
        if (window.allDay) return "All day"
        val start = timeOf(startsAt, window.zone)
        val end = window.duration()?.let { timeOf(startsAt.plus(it), window.zone) }
        return if (end == null) start else "$start – $end"
    }

    /** Named so a reader can tell "arranged elsewhere" from a mistake. */
    fun zoneNote(window: TimeWindow, readerZone: ZoneId): String? =
        if (window.zone == readerZone || window.allDay) null
        else "Times shown in ${window.zone.getDisplayName(java.time.format.TextStyle.SHORT, Locale.getDefault())}"

    fun phase(phase: GatheringPhase): String = when (phase) {
        GatheringPhase.Upcoming -> "Coming up"
        GatheringPhase.Happening -> "Happening now"
        GatheringPhase.Finished -> "Finished"
        GatheringPhase.Cancelled -> "Called off"
    }

    fun rsvp(answer: Rsvp?): String = when (answer) {
        Rsvp.Going -> "Going"
        Rsvp.Maybe -> "Maybe"
        Rsvp.Declined -> "Can't go"
        Rsvp.Pending -> "Not answered"
        // Null is not "no answer": they were never asked, and the screen must not imply otherwise.
        null -> "Not invited"
    }

    /** The host's headcount. Zeroes are left out so the line stays readable. */
    fun summary(summary: RsvpSummary): String {
        if (summary.invited == 0) return "Nobody invited yet"
        return buildList {
            if (summary.going > 0) add("${summary.going} going")
            if (summary.maybe > 0) add("${summary.maybe} maybe")
            if (summary.declined > 0) add("${summary.declined} can't")
            if (summary.pending > 0) add("${summary.pending} haven't answered")
        }.joinToString(" · ")
    }

    /**
     * How an attendee's journey reads. None of these implies lateness, and none of them
     * treats a gap in knowledge as a decision the person made.
     */
    fun arrival(state: ArrivalState): String = when (state) {
        ArrivalState.NotStarted -> "Not set off yet"
        ArrivalState.EnRoute -> "On the way"
        ArrivalState.Arrived -> "Arrived"
        ArrivalState.NotSharing -> "Not sharing their journey"
        ArrivalState.Unavailable -> "No recent update"
    }

    /**
     * One attendee's journey, with the arrival time where there is one (docs/adr/0044).
     *
     * The time is only ever attached to [ArrivalState.EnRoute], and the domain guarantees
     * that is the only state carrying one — so this reads the ETA rather than deciding
     * whether there ought to be one. "About" is not hedging: an ETA is an estimate, and a
     * product that prints a precise minute invites a family to treat it as a promise.
     */
    fun arrivalLine(line: AttendeeArrival, zone: ZoneId): String {
        val eta = line.eta ?: return arrival(line.state)
        return arrival(line.state) + " · about " + timeOf(eta.arrivalAt, zone)
    }

    fun sync(state: SyncState): String? = when (state) {
        SyncState.Saved -> null
        SyncState.Saving -> "Saving…"
        SyncState.WaitingToSync -> "Waiting to sync"
        SyncState.Failed -> "Couldn't save"
    }

    fun tasksDue(count: Int): String = if (count == 1) "1 task due today" else "$count tasks due today"

    fun shopping(count: Int): String = if (count == 1) "1 thing to buy" else "$count things to buy"
}
