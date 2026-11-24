package com.cirava.app.features.planner

import com.cirava.app.core.text.UiText
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.planner.Announcement
import com.cirava.app.domain.planner.Birthday
import com.cirava.app.domain.planner.GatheringId
import com.cirava.app.domain.planner.GatheringView
import com.cirava.app.domain.planner.Rsvp
import com.cirava.app.domain.planner.AttendeeArrival
import com.cirava.app.domain.planner.ShoppingItem
import com.cirava.app.domain.planner.ShoppingItemId
import com.cirava.app.domain.planner.ShoppingList
import com.cirava.app.domain.planner.ShoppingListId
import com.cirava.app.domain.planner.Task
import com.cirava.app.domain.planner.TaskId
import com.cirava.app.domain.planner.TodayView
import com.cirava.app.domain.planner.Venue
import kotlinx.coroutines.flow.StateFlow
import java.time.Instant
import java.time.LocalDate

/**
 * How far a change has actually got.
 *
 * These exist so the screen never implies more than is true. A tick that is still in the
 * app's hands says so; one the server refused says that too. "Saved" is only ever shown
 * after the server said it was.
 */
enum class SyncState {
    Saved,
    Saving,
    WaitingToSync,
    Failed
}

/** One circle the person can plan in. */
data class PlannerCircle(val circleId: CircleId, val name: String)

/** What the planner surfaces render. */
data class PlannerUi(
    val circles: List<PlannerCircle> = emptyList(),
    val selected: CircleId? = null,
    val today: TodayView? = null,
    val calendar: List<GatheringView> = emptyList(),
    val tasks: List<Task> = emptyList(),
    val lists: List<ShoppingList> = emptyList(),
    val items: Map<String, List<ShoppingItem>> = emptyMap(),
    val birthdays: List<Birthday> = emptyList(),
    val announcements: List<Announcement> = emptyList(),
    val loading: Boolean = false,
    val sync: SyncState = SyncState.Saved,
    /** Set when something could not be done, in words a person can act on. */
    val message: UiText? = null,
    /** False on a build with no backend: the planner is shared, so it needs one. */
    val available: Boolean = true,
    /** The month the calendar is showing. */
    val month: LocalDate = LocalDate.now(),
    /** Who is reading, so a screen can tell "mine" from "someone else's" without guessing. */
    val me: com.cirava.app.domain.identity.AccountId? = null,
    /** How many changes are still waiting to reach the server. Zero when everything is saved. */
    val pending: Int = 0,
    /** The gathering the detail screen is showing, and who is coming to it. */
    val open: GatheringView? = null,
    val openAttendees: List<AttendeeArrival> = emptyList(),
    /** Whether the reader is an owner or admin of the selected circle, who may take down anybody's announcement. */
    val canManage: Boolean = false,
    /**
     * Why the last read of the planner did not complete, if it did not. Separate from [message], which
     * is about a change the person made: this one says what is on screen may be out of date.
     */
    val loadProblem: UiText? = null,
    /** The selected circle's other active members, so a gathering can invite them by name. */
    val members: List<com.cirava.app.domain.identity.AccountId> = emptyList(),
    /** Tasks ticked off on this phone this session, newest first, so a tick can be undone. */
    val recentlyDone: List<Task> = emptyList(),
    /** A day the calendar should open on (the one a gathering was just planned for). */
    val focus: LocalDate? = null
)

/**
 * What the planner screens need from whoever drives them. `PlannerViewModel` is the
 * production implementation; screens depend only on this, so they can be rendered from a
 * fixture in a test.
 */
interface PlannerHost {
    val state: StateFlow<PlannerUi>

    fun selectCircle(circleId: CircleId)

    /** Loads Today and the current month. Both are windowed reads, never "everything". */
    fun refresh()

    fun showMonth(month: LocalDate)

    /** Opens the calendar on [day]'s month with [day] chosen. */
    fun focusOn(day: LocalDate)

    fun createGathering(
        title: String,
        startsAt: Instant,
        endsAt: Instant?,
        allDay: Boolean,
        venue: Venue?,
        invite: List<String>,
        /** True once the server has the gathering; false when it was refused or could not be sent. */
        onSettled: (Boolean) -> Unit = {}
    )

    /**
     * The venue a gathering is being created with, and whether the map is currently being used to
     * choose one (docs/adr/0046).
     *
     * Held here rather than in the screen because choosing a point means leaving the create screen
     * for the map and coming back, and a draft that lived in a composable would not survive that.
     */
    val gatheringDraft: StateFlow<GatheringDraft>

    /** Clears any previous draft. Called when the create screen opens, never on every recomposition. */
    fun startGatheringDraft()

    fun chooseVenue(venue: Venue)

    fun clearVenue()

    /** The map is about to be used for a venue: its next long press is a venue, not a new place. */
    fun beginPickingVenueOnMap()

    /** The map stops answering the venue picker, whether or not it picked a point. */
    fun stopPickingOnMap()

    /** A point came back from the map. The label is asked for on the picker, not invented here. */
    fun venuePointPicked(coordinate: com.cirava.app.domain.location.Coordinate)

    fun cancelGatheringDraft()

    /** The form changed (a name typed, a day or time chosen, someone invited). */
    fun editGatheringDraft(draft: GatheringDraft)

    /** Opens the form on a gathering that exists, holding what it says now. */
    fun editGathering(view: GatheringView)

    /**
     * Saves the form over the gathering being edited. Refused as a conflict if somebody changed it since
     * the form opened; the form stays as it was either way.
     */
    fun updateGathering(
        title: String,
        startsAt: Instant,
        endsAt: Instant?,
        allDay: Boolean,
        venue: Venue?,
        invite: List<String>,
        onSettled: (Boolean) -> Unit = {}
    )

    fun respond(gatheringId: GatheringId, answer: Rsvp, shareArrival: Boolean)

    fun cancelGathering(gatheringId: GatheringId)

    fun createTask(title: String, dueAt: Instant?, assignment: com.cirava.app.domain.planner.Assignment = com.cirava.app.domain.planner.Assignment.Unassigned)
    fun assignTask(taskId: TaskId, assignment: com.cirava.app.domain.planner.Assignment)
    fun setTaskCompleted(taskId: TaskId, completed: Boolean)
    fun deleteTask(taskId: TaskId)

    fun createShoppingList(title: String)
    fun renameShoppingList(listId: ShoppingListId, title: String)
    fun deleteShoppingList(listId: ShoppingListId)
    fun addShoppingItem(listId: ShoppingListId, name: String, quantity: String?)
    fun setItemCompleted(itemId: ShoppingItemId, completed: Boolean)
    fun removeShoppingItem(itemId: ShoppingItemId)
    fun removeBirthday(birthdayId: com.cirava.app.domain.planner.BirthdayId)
    fun removeAnnouncement(announcementId: com.cirava.app.domain.planner.AnnouncementId)

    fun addBirthday(name: String, month: Int, day: Int, year: Int?)
    /** [onSettled] answers true once the notice is sent or safely queued, false if it was refused or invalid. */
    fun postAnnouncement(body: String, expiresAt: Instant?, onSettled: (Boolean) -> Unit = {})

    /** Opens one gathering, with its attendees, for the detail screen. */
    fun openGathering(gatheringId: GatheringId)
    fun closeGathering()

    fun clearMessage()
}

/**
 * A gathering being created: the venue chosen so far, and the map handoff in progress.
 *
 * [pickedPoint] is a coordinate without a name, which is not yet a [Venue] — the picker asks what to
 * call it, because "31.5204, 74.3587" is not a place anybody recognises and the label is what the
 * whole circle will read.
 */
data class GatheringDraft(
    val venue: Venue? = null,
    val pickingOnMap: Boolean = false,
    val pickedPoint: com.cirava.app.domain.location.Coordinate? = null,
    // The form itself (2026-11-23): kept here, not in the screen, so the venue picker and the map can
    // come and go without taking the name, the day or the time with them.
    val title: String = "",
    /** Null until chosen: the screen then offers this evening, or tomorrow's. */
    val date: java.time.LocalDate? = null,
    val time: java.time.LocalTime? = null,
    val allDay: Boolean = false,
    val invited: Set<String> = emptySet(),
    /** The gathering being edited, and the version the form was opened on. Null for a new one. */
    val editing: GatheringId? = null,
    val seen: Instant? = null,
    /** The zone its times are written in, how long it lasts and when it was: kept unless changed. */
    val zone: java.time.ZoneId? = null,
    val length: java.time.Duration? = null,
    val originalStart: Instant? = null,
    val hadVenue: Boolean = false
) {
    /** A venue was chosen: the map stops answering, and nothing typed so far is touched. */
    fun withVenue(chosen: Venue): GatheringDraft = copy(venue = chosen, pickingOnMap = false, pickedPoint = null)

    /** The venue removed; again, nothing else. */
    fun withoutVenue(): GatheringDraft = copy(venue = null, pickedPoint = null)

    companion object {
        /** The form, opened on a gathering that exists. */
        fun of(view: GatheringView): GatheringDraft {
            val g = view.gathering
            val local = g.window.startsAt.atZone(g.window.zone)
            return GatheringDraft(
                venue = g.venue, title = g.title, date = local.toLocalDate(),
                time = local.toLocalTime().takeUnless { g.window.allDay }, allDay = g.window.allDay,
                editing = g.id, seen = g.updatedAt, zone = g.window.zone, length = g.window.duration(),
                originalStart = g.window.startsAt, hadVenue = g.venue != null
            )
        }
    }
}

/** Keeps the tasks ticked off this session (2026-11-23), so an accidental tick can be undone. */
object RecentlyDone {
    const val LIMIT = 5

    fun after(ui: PlannerUi, taskId: TaskId, completed: Boolean, me: com.cirava.app.domain.identity.AccountId?, now: Instant): List<Task> {
        val rest = ui.recentlyDone.filterNot { it.id == taskId }
        if (!completed) return rest
        val task = ui.tasks.firstOrNull { it.id == taskId } ?: return ui.recentlyDone
        val by = me ?: return ui.recentlyDone
        return (listOf(task.complete(by, now)) + rest).take(LIMIT)
    }

    /** What the screen shows: ticked here, and not back in the open list from the server. */
    fun shown(ui: PlannerUi): List<Task> = ui.recentlyDone.filter { done -> ui.tasks.none { it.id == done.id } }
}
