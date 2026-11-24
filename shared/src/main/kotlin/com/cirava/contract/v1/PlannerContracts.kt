package com.cirava.contract.v1

import kotlinx.serialization.Serializable
import java.time.Instant

/**
 * The family planner over Cirava's own API (docs/adr/0044).
 *
 * A venue carries a coordinate here, which a trip deliberately never does: a venue is the
 * address on an invitation, and an attendee cannot be sent somewhere the server refuses
 * to hold. Nothing else geographic crosses this wire — no attendee positions, no routes,
 * no polylines. Where an attendee *is* remains the location cloud's question, under its
 * own grant.
 */
@Serializable
data class VenueDto(
    val label: String,
    val latitude: Double,
    val longitude: Double,
    val address: String? = null,
    /** [VenueSources]. */
    val source: String
)

@Serializable
data class RecurrenceDto(
    /** [RecurrenceFrequencies]. */
    val freq: String,
    val interval: Int = 1,
    /** ISO day numbers, 1 = Monday. Weekly only. */
    val byWeekday: List<Int> = emptyList(),
    @Serializable(InstantIso::class) val until: Instant? = null,
    val count: Int? = null
)

@Serializable
data class GatheringDto(
    val gatheringId: String,
    val circleId: String,
    val host: String,
    val title: String,
    val notes: String? = null,
    @Serializable(InstantIso::class) val startsAt: Instant,
    @Serializable(InstantIso::class) val endsAt: Instant? = null,
    /** The IANA zone the gathering was scheduled in — not the reader's. */
    val zone: String,
    val allDay: Boolean = false,
    val venue: VenueDto? = null,
    val recurrence: RecurrenceDto? = null,
    /** [GatheringLifecycles]. */
    val lifecycle: String,
    /** [GatheringVisibilities]. */
    val visibility: String,
    @Serializable(InstantIso::class) val createdAt: Instant,
    @Serializable(InstantIso::class) val updatedAt: Instant,
    @Serializable(InstantIso::class) val cancelledAt: Instant? = null,
    /**
     * The reader's own invitation, when they have one. Null means they were not invited —
     * which is a different answer from [RsvpStates.PENDING] and must stay so.
     */
    val myRsvp: String? = null,
    /** Counts only. Who answered what is a separate, authorized read. */
    val rsvp: RsvpSummaryDto = RsvpSummaryDto(),
    /**
     * Whether the **reader** is currently letting the circle see them on the way to this one
     * (docs/adr/0044). Their own grant and nobody else's, evaluated against the clock.
     *
     * Sent so the switch can open in the position the person actually left it in, and so the
     * app links a trip to this gathering only where that choice was made.
     */
    val sharingArrival: Boolean = false
)

@Serializable
data class RsvpSummaryDto(
    val going: Int = 0,
    val maybe: Int = 0,
    val declined: Int = 0,
    val pending: Int = 0
)

/** One occurrence of a gathering inside the window the caller asked for. */
@Serializable
data class OccurrenceDto(
    val gatheringId: String,
    @Serializable(InstantIso::class) val startsAt: Instant,
    @Serializable(InstantIso::class) val endsAt: Instant? = null
)

@Serializable
data class CreateGatheringRequest(
    /** The device's own id, so a retried create is the same gathering rather than a second one. */
    val gatheringId: String,
    val title: String,
    val notes: String? = null,
    @Serializable(InstantIso::class) val startsAt: Instant,
    @Serializable(InstantIso::class) val endsAt: Instant? = null,
    val zone: String,
    val allDay: Boolean = false,
    val venue: VenueDto? = null,
    val recurrence: RecurrenceDto? = null,
    val visibility: String = GatheringVisibilities.CIRCLE,
    /** Who to invite. The host is not listed here; hosting is not an RSVP. */
    val invite: List<String> = emptyList()
)

@Serializable
data class UpdateGatheringRequest(
    val title: String? = null,
    val notes: String? = null,
    @Serializable(InstantIso::class) val startsAt: Instant? = null,
    @Serializable(InstantIso::class) val endsAt: Instant? = null,
    val zone: String? = null,
    val allDay: Boolean? = null,
    val venue: VenueDto? = null,
    /** Takes the venue off. Absent venue alone means "unchanged", so removing one needs saying. */
    val clearVenue: Boolean = false,
    val visibility: String? = null,
    /**
     * The row version the editor last saw. The server refuses a write built on a stale read
     * rather than silently overwriting somebody else's change.
     */
    @Serializable(InstantIso::class) val ifUnchangedSince: Instant? = null
)

@Serializable
data class RespondToGatheringRequest(
    /** [RsvpStates], and never `Pending`: answering is not the same as being asked again. */
    val rsvp: String,
    /** Whether to let this circle see you on your way. Separate from the answer, on purpose. */
    val shareArrival: Boolean = false
)

@Serializable
data class InviteRequest(val accounts: List<String>)

@Serializable
data class GatheringResponse(val gathering: GatheringDto, @Serializable(InstantIso::class) val serverTime: Instant)

@Serializable
data class CalendarResponse(
    val circleId: String,
    val gatherings: List<GatheringDto> = emptyList(),
    /** Every occurrence inside the requested window, series expanded and exceptions applied. */
    val occurrences: List<OccurrenceDto> = emptyList(),
    @Serializable(InstantIso::class) val serverTime: Instant
)

/** One attendee as the reader is allowed to see them. */
@Serializable
data class AttendeeDto(
    val accountId: String,
    val rsvp: String,
    /** [ArrivalStates]. */
    val arrival: String,
    @Serializable(InstantIso::class) val etaAt: Instant? = null
)

@Serializable
data class AttendeesResponse(
    val gatheringId: String,
    val attendees: List<AttendeeDto> = emptyList(),
    @Serializable(InstantIso::class) val serverTime: Instant
)

// ---- tasks ---------------------------------------------------------------------------------------

@Serializable
data class TaskDto(
    val taskId: String,
    val circleId: String,
    val creator: String,
    val title: String,
    val notes: String? = null,
    /** [Assignments]. */
    val assignKind: String,
    val assignee: String? = null,
    @Serializable(InstantIso::class) val dueAt: Instant? = null,
    /** [TaskStates]. Overdue is not here: it is a comparison the reader makes with its own clock. */
    val state: String,
    val completedBy: String? = null,
    @Serializable(InstantIso::class) val completedAt: Instant? = null,
    val gatheringId: String? = null,
    @Serializable(InstantIso::class) val createdAt: Instant,
    @Serializable(InstantIso::class) val updatedAt: Instant
)

@Serializable
data class CreateTaskRequest(
    val taskId: String,
    val title: String,
    val notes: String? = null,
    val assignKind: String = Assignments.UNASSIGNED,
    val assignee: String? = null,
    @Serializable(InstantIso::class) val dueAt: Instant? = null,
    val gatheringId: String? = null
)

@Serializable
data class UpdateTaskRequest(
    val title: String? = null,
    val notes: String? = null,
    val assignKind: String? = null,
    val assignee: String? = null,
    @Serializable(InstantIso::class) val dueAt: Instant? = null,
    val state: String? = null,
    @Serializable(InstantIso::class) val ifUnchangedSince: Instant? = null
)

@Serializable
data class TaskResponse(val task: TaskDto, @Serializable(InstantIso::class) val serverTime: Instant)

@Serializable
data class TasksResponse(
    val circleId: String,
    val tasks: List<TaskDto> = emptyList(),
    @Serializable(InstantIso::class) val serverTime: Instant
)

// ---- shopping ------------------------------------------------------------------------------------

@Serializable
data class ShoppingListDto(
    val listId: String,
    val circleId: String,
    val creator: String,
    val title: String,
    val archived: Boolean = false,
    @Serializable(InstantIso::class) val createdAt: Instant,
    @Serializable(InstantIso::class) val updatedAt: Instant
)

@Serializable
data class ShoppingItemDto(
    val itemId: String,
    val listId: String,
    val name: String,
    val quantity: String? = null,
    val notes: String? = null,
    val category: String? = null,
    val assignKind: String = Assignments.UNASSIGNED,
    val assignee: String? = null,
    val completedBy: String? = null,
    @Serializable(InstantIso::class) val completedAt: Instant? = null,
    val addedBy: String,
    @Serializable(InstantIso::class) val createdAt: Instant,
    @Serializable(InstantIso::class) val updatedAt: Instant
)

@Serializable
data class CreateShoppingListRequest(val listId: String, val title: String)

@Serializable
data class UpdateShoppingListRequest(val title: String)

@Serializable
data class CreateShoppingItemRequest(
    val itemId: String,
    val name: String,
    val quantity: String? = null,
    val notes: String? = null,
    val category: String? = null,
    val assignKind: String = Assignments.UNASSIGNED,
    val assignee: String? = null
)

@Serializable
data class UpdateShoppingItemRequest(
    val name: String? = null,
    val quantity: String? = null,
    val notes: String? = null,
    val category: String? = null,
    val assignKind: String? = null,
    val assignee: String? = null,
    /** True ticks it off, false unticks it. Ticking twice is the same tick, not a toggle. */
    val completed: Boolean? = null
)

@Serializable
data class ShoppingListsResponse(
    val circleId: String,
    val lists: List<ShoppingListDto> = emptyList(),
    @Serializable(InstantIso::class) val serverTime: Instant
)

@Serializable
data class ShoppingItemsResponse(
    val listId: String,
    val items: List<ShoppingItemDto> = emptyList(),
    @Serializable(InstantIso::class) val serverTime: Instant
)

// ---- birthdays and announcements -------------------------------------------------------------------

@Serializable
data class BirthdayDto(
    val birthdayId: String,
    val circleId: String,
    val subjectAccount: String? = null,
    val subjectName: String? = null,
    val month: Int,
    val day: Int,
    val year: Int? = null,
    val note: String? = null,
    val remind: Boolean = true,
    val addedBy: String
)

@Serializable
data class CreateBirthdayRequest(
    val birthdayId: String,
    val subjectAccount: String? = null,
    val subjectName: String? = null,
    val month: Int,
    val day: Int,
    val year: Int? = null,
    val note: String? = null,
    val remind: Boolean = true
)

@Serializable
data class BirthdaysResponse(
    val circleId: String,
    val birthdays: List<BirthdayDto> = emptyList(),
    @Serializable(InstantIso::class) val serverTime: Instant
)

@Serializable
data class AnnouncementDto(
    val announcementId: String,
    val circleId: String,
    val author: String,
    val body: String,
    @Serializable(InstantIso::class) val postedAt: Instant,
    @Serializable(InstantIso::class) val expiresAt: Instant? = null
)

@Serializable
data class CreateAnnouncementRequest(
    val announcementId: String,
    val body: String,
    @Serializable(InstantIso::class) val expiresAt: Instant? = null
)

@Serializable
data class AnnouncementsResponse(
    val circleId: String,
    val announcements: List<AnnouncementDto> = emptyList(),
    @Serializable(InstantIso::class) val serverTime: Instant
)

// ---- vocabularies ----------------------------------------------------------------------------------

object VenueSources {
    const val SAVED_PLACE = "SavedPlace"
    const val PROVIDER_PLACE = "ProviderPlace"
    const val MAP_POINT = "MapPoint"
    val all = setOf(SAVED_PLACE, PROVIDER_PLACE, MAP_POINT)
}

object RecurrenceFrequencies {
    const val DAILY = "Daily"
    const val WEEKLY = "Weekly"
    const val MONTHLY = "Monthly"
    val all = setOf(DAILY, WEEKLY, MONTHLY)
}

object GatheringLifecycles {
    const val SCHEDULED = "Scheduled"
    const val CANCELLED = "Cancelled"
    val all = setOf(SCHEDULED, CANCELLED)
}

object GatheringVisibilities {
    const val CIRCLE = "Circle"
    const val INVITED_ONLY = "InvitedOnly"
    val all = setOf(CIRCLE, INVITED_ONLY)
}

object RsvpStates {
    const val PENDING = "Pending"
    const val GOING = "Going"
    const val MAYBE = "Maybe"
    const val DECLINED = "Declined"
    val answers = setOf(GOING, MAYBE, DECLINED)
    val all = answers + PENDING
}

object ArrivalStates {
    const val NOT_STARTED = "NotStarted"
    const val EN_ROUTE = "EnRoute"
    const val ARRIVED = "Arrived"
    const val NOT_SHARING = "NotSharing"
    const val UNAVAILABLE = "Unavailable"
    val all = setOf(NOT_STARTED, EN_ROUTE, ARRIVED, NOT_SHARING, UNAVAILABLE)
}

object TaskStates {
    const val OPEN = "Open"
    const val COMPLETED = "Completed"
    const val CANCELLED = "Cancelled"
    val all = setOf(OPEN, COMPLETED, CANCELLED)
}

object Assignments {
    const val UNASSIGNED = "Unassigned"
    const val MEMBER = "Member"
    const val WHOLE_CIRCLE = "WholeCircle"
    val all = setOf(UNASSIGNED, MEMBER, WHOLE_CIRCLE)
}

/** Why a planner call was refused. Finer than the HTTP code, and free of internal detail. */
object PlannerReasons {
    const val GATHERING_NOT_FOUND = "GatheringNotFound"
    const val TASK_NOT_FOUND = "TaskNotFound"
    const val LIST_NOT_FOUND = "ShoppingListNotFound"
    const val ITEM_NOT_FOUND = "ShoppingItemNotFound"
    const val NOT_THE_HOST = "NotTheHost"
    const val NOT_INVITED = "NotInvited"
    const val GATHERING_CANCELLED = "GatheringCancelled"
    const val NOT_A_MEMBER = "NotAMember"
    /** Somebody else changed it since this editor last read it. */
    const val STALE_WRITE = "StaleWrite"
}

/** Bounds the server enforces, published so a client refuses locally what the server would refuse. */
object PlannerLimits {
    const val MAX_TITLE_LENGTH = 140
    const val MAX_NOTES_LENGTH = 2_000
    const val MAX_BODY_LENGTH = 500
    const val MAX_INVITES_PER_CALL = 50

    /** The widest calendar window one call may ask for. Beyond this, paginate by window. */
    const val MAX_CALENDAR_DAYS = 120L

    /** How long a finished announcement or a cancelled gathering lingers before upkeep drops it. */
    const val CANCELLED_RETENTION_DAYS = 30L
}

/**
 * What changed, for the realtime frame. The frame carries a kind and an id and never the object
 * itself: the reader fetches it through the authorized read, so a frame cannot become a way past
 * a permission (docs/adr/0044).
 */
object PlannerChangeKinds {
    const val GATHERING = "Gathering"
    const val GATHERING_CANCELLED = "GatheringCancelled"
    const val RSVP = "Rsvp"
    const val TASK = "Task"
    const val SHOPPING_LIST = "ShoppingList"
    const val SHOPPING_ITEM = "ShoppingItem"
    const val BIRTHDAY = "Birthday"
    const val ANNOUNCEMENT = "Announcement"
    val all = setOf(GATHERING, GATHERING_CANCELLED, RSVP, TASK, SHOPPING_LIST, SHOPPING_ITEM, BIRTHDAY, ANNOUNCEMENT)
}
