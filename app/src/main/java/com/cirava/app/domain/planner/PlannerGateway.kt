package com.cirava.app.domain.planner

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import java.time.Instant

/**
 * One gathering as this reader is allowed to see it, with the counts the host needs and
 * the occurrences that fall inside the window they asked for.
 */
data class GatheringView(
    val gathering: Gathering,
    /** This reader's own answer. **Null means they were not invited**, which is not [Rsvp.Pending]. */
    val myRsvp: Rsvp?,
    val summary: RsvpSummary,
    val occurrences: List<Instant> = emptyList(),
    /**
     * Whether this reader currently lets the circle see them on the way to it (docs/adr/0044).
     *
     * Two things depend on it: the switch opens in the position they left it in rather than
     * always claiming "off", and a trip to this gathering is linked to it only where this is
     * true — the consent is what makes the link worth having.
     */
    val sharingArrival: Boolean = false
)

/** Why a planner call could not be completed. Each is something a person can be told. */
enum class PlannerError {
    NoNetwork,
    NotAuthorized,
    NotFound,
    /** Somebody else changed it while this person was editing. */
    Conflict,
    Rejected,
    Unavailable
}

sealed interface PlannerOutcome<out T> {
    data class Ok<T>(val value: T) : PlannerOutcome<T>
    data class Err(val error: PlannerError) : PlannerOutcome<Nothing>
}

/**
 * The circle's planner, on the server (docs/adr/0044).
 *
 * The window on [calendar] is required rather than optional on purpose: a planner that can
 * be asked for everything eventually is, and that is the call that gets slow. Callers say
 * what they are showing.
 */
interface PlannerGateway {

    suspend fun calendar(circleId: CircleId, from: Instant, to: Instant): PlannerOutcome<List<GatheringView>>

    suspend fun gathering(gatheringId: GatheringId): PlannerOutcome<GatheringView>

    suspend fun attendees(gatheringId: GatheringId): PlannerOutcome<List<AttendeeArrival>>

    suspend fun createGathering(
        circleId: CircleId,
        gathering: Gathering,
        invite: List<AccountId>
    ): PlannerOutcome<GatheringView>

    suspend fun updateGathering(
        gatheringId: GatheringId,
        title: String? = null,
        notes: String? = null,
        window: TimeWindow? = null,
        venue: Venue? = null,
        /** The version the editor last saw; the server refuses a write built on a stale read. */
        ifUnchangedSince: Instant? = null,
        /** Takes the venue off; a null [venue] alone leaves it as it was. */
        clearVenue: Boolean = false
    ): PlannerOutcome<GatheringView>

    suspend fun cancelGathering(gatheringId: GatheringId): PlannerOutcome<GatheringView>

    /**
     * An answer, and the separate choice about being seen on the way. They are separate
     * because coming somewhere is not agreeing to be followed to it.
     */
    suspend fun respond(gatheringId: GatheringId, answer: Rsvp, shareArrival: Boolean): PlannerOutcome<GatheringView>

    suspend fun invite(gatheringId: GatheringId, accounts: List<AccountId>): PlannerOutcome<GatheringView>

    suspend fun tasks(circleId: CircleId): PlannerOutcome<List<Task>>
    suspend fun createTask(circleId: CircleId, task: Task): PlannerOutcome<Task>
    suspend fun setTaskCompleted(taskId: TaskId, completed: Boolean): PlannerOutcome<Task>
    suspend fun assignTask(taskId: TaskId, assignment: Assignment): PlannerOutcome<Task>
    suspend fun deleteTask(taskId: TaskId): PlannerOutcome<Unit>

    suspend fun shoppingLists(circleId: CircleId): PlannerOutcome<List<ShoppingList>>
    suspend fun createShoppingList(circleId: CircleId, list: ShoppingList): PlannerOutcome<ShoppingList>
    suspend fun renameShoppingList(listId: ShoppingListId, title: String): PlannerOutcome<Unit>
    suspend fun deleteShoppingList(listId: ShoppingListId): PlannerOutcome<Unit>
    suspend fun shoppingItems(listId: ShoppingListId): PlannerOutcome<List<ShoppingItem>>
    suspend fun addShoppingItem(listId: ShoppingListId, item: ShoppingItem): PlannerOutcome<ShoppingItem>
    suspend fun setItemCompleted(itemId: ShoppingItemId, completed: Boolean): PlannerOutcome<ShoppingItem>
    suspend fun removeShoppingItem(itemId: ShoppingItemId): PlannerOutcome<Unit>

    suspend fun birthdays(circleId: CircleId): PlannerOutcome<List<Birthday>>
    suspend fun addBirthday(circleId: CircleId, birthday: Birthday): PlannerOutcome<Birthday>
    suspend fun removeBirthday(birthdayId: BirthdayId): PlannerOutcome<Unit>

    suspend fun announcements(circleId: CircleId): PlannerOutcome<List<Announcement>>
    suspend fun postAnnouncement(circleId: CircleId, announcement: Announcement): PlannerOutcome<Announcement>
    suspend fun removeAnnouncement(announcementId: AnnouncementId): PlannerOutcome<Unit>
}

/**
 * The planner on a build with no backend. Every call reports that it is unavailable rather
 * than pretending: a person told their family can see Friday's dinner, when no server was
 * ever told about it, has been misled about the only thing they asked for.
 */
object UnavailablePlannerGateway : PlannerGateway {
    private fun <T> no(): PlannerOutcome<T> = PlannerOutcome.Err(PlannerError.Unavailable)

    override suspend fun calendar(circleId: CircleId, from: Instant, to: Instant) = no<List<GatheringView>>()
    override suspend fun gathering(gatheringId: GatheringId) = no<GatheringView>()
    override suspend fun attendees(gatheringId: GatheringId) = no<List<AttendeeArrival>>()
    override suspend fun createGathering(circleId: CircleId, gathering: Gathering, invite: List<AccountId>) = no<GatheringView>()
    override suspend fun updateGathering(gatheringId: GatheringId, title: String?, notes: String?, window: TimeWindow?, venue: Venue?, ifUnchangedSince: Instant?, clearVenue: Boolean) = no<GatheringView>()
    override suspend fun cancelGathering(gatheringId: GatheringId) = no<GatheringView>()
    override suspend fun respond(gatheringId: GatheringId, answer: Rsvp, shareArrival: Boolean) = no<GatheringView>()
    override suspend fun invite(gatheringId: GatheringId, accounts: List<AccountId>) = no<GatheringView>()
    override suspend fun tasks(circleId: CircleId) = no<List<Task>>()
    override suspend fun createTask(circleId: CircleId, task: Task) = no<Task>()
    override suspend fun setTaskCompleted(taskId: TaskId, completed: Boolean) = no<Task>()
    override suspend fun assignTask(taskId: TaskId, assignment: Assignment) = no<Task>()
    override suspend fun deleteTask(taskId: TaskId) = no<Unit>()
    override suspend fun shoppingLists(circleId: CircleId) = no<List<ShoppingList>>()
    override suspend fun createShoppingList(circleId: CircleId, list: ShoppingList) = no<ShoppingList>()
    override suspend fun renameShoppingList(listId: ShoppingListId, title: String) = no<Unit>()
    override suspend fun deleteShoppingList(listId: ShoppingListId) = no<Unit>()
    override suspend fun shoppingItems(listId: ShoppingListId) = no<List<ShoppingItem>>()
    override suspend fun addShoppingItem(listId: ShoppingListId, item: ShoppingItem) = no<ShoppingItem>()
    override suspend fun setItemCompleted(itemId: ShoppingItemId, completed: Boolean) = no<ShoppingItem>()
    override suspend fun removeShoppingItem(itemId: ShoppingItemId) = no<Unit>()
    override suspend fun birthdays(circleId: CircleId) = no<List<Birthday>>()
    override suspend fun addBirthday(circleId: CircleId, birthday: Birthday) = no<Birthday>()
    override suspend fun removeBirthday(birthdayId: BirthdayId) = no<Unit>()
    override suspend fun announcements(circleId: CircleId) = no<List<Announcement>>()
    override suspend fun postAnnouncement(circleId: CircleId, announcement: Announcement) = no<Announcement>()
    override suspend fun removeAnnouncement(announcementId: AnnouncementId) = no<Unit>()
}
