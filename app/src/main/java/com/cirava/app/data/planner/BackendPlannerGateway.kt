package com.cirava.app.data.planner

import com.cirava.app.core.security.Secret
import com.cirava.app.data.identity.ApiResult
import com.cirava.app.data.identity.KtorIdentityApi
import com.cirava.app.data.identity.SessionAccess
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AccountOutcome
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.planner.Announcement
import com.cirava.app.domain.planner.AnnouncementId
import com.cirava.app.domain.planner.ArrivalState
import com.cirava.app.domain.planner.Assignment
import com.cirava.app.domain.planner.AttendeeArrival
import com.cirava.app.domain.planner.Birthday
import com.cirava.app.domain.planner.BirthdayId
import com.cirava.app.domain.planner.BirthdaySubject
import com.cirava.app.domain.planner.Gathering
import com.cirava.app.domain.planner.GatheringId
import com.cirava.app.domain.planner.GatheringLifecycle
import com.cirava.app.domain.planner.GatheringView
import com.cirava.app.domain.planner.GatheringVisibility
import com.cirava.app.domain.planner.PlannerError
import com.cirava.app.domain.planner.PlannerGateway
import com.cirava.app.domain.planner.PlannerOutcome
import com.cirava.app.domain.planner.Recurrence
import com.cirava.app.domain.planner.RecurrenceFrequency
import com.cirava.app.domain.planner.Rsvp
import com.cirava.app.domain.planner.RsvpSummary
import com.cirava.app.domain.planner.ShoppingItem
import com.cirava.app.domain.planner.ShoppingItemId
import com.cirava.app.domain.planner.ShoppingList
import com.cirava.app.domain.planner.ShoppingListId
import com.cirava.app.domain.planner.Task
import com.cirava.app.domain.planner.TaskId
import com.cirava.app.domain.planner.TaskState
import com.cirava.app.domain.planner.TimeWindow
import com.cirava.app.domain.planner.Venue
import com.cirava.app.domain.planner.VenueSource
import com.cirava.contract.v1.AnnouncementDto
import com.cirava.contract.v1.AnnouncementsResponse
import com.cirava.contract.v1.AttendeesResponse
import com.cirava.contract.v1.BirthdayDto
import com.cirava.contract.v1.BirthdaysResponse
import com.cirava.contract.v1.CalendarResponse
import com.cirava.contract.v1.CreateAnnouncementRequest
import com.cirava.contract.v1.CreateBirthdayRequest
import com.cirava.contract.v1.CreateGatheringRequest
import com.cirava.contract.v1.CreateShoppingItemRequest
import com.cirava.contract.v1.CreateShoppingListRequest
import com.cirava.contract.v1.CreateTaskRequest
import com.cirava.contract.v1.GatheringDto
import com.cirava.contract.v1.GatheringResponse
import com.cirava.contract.v1.InviteRequest
import com.cirava.contract.v1.RecurrenceDto
import com.cirava.contract.v1.RespondToGatheringRequest
import com.cirava.contract.v1.ShoppingItemDto
import com.cirava.contract.v1.ShoppingItemsResponse
import com.cirava.contract.v1.ShoppingListDto
import com.cirava.contract.v1.ShoppingListsResponse
import com.cirava.contract.v1.TaskDto
import com.cirava.contract.v1.TaskResponse
import com.cirava.contract.v1.TasksResponse
import com.cirava.contract.v1.UpdateGatheringRequest
import com.cirava.contract.v1.UpdateShoppingItemRequest
import com.cirava.contract.v1.UpdateShoppingListRequest
import com.cirava.contract.v1.UpdateTaskRequest
import com.cirava.contract.v1.VenueDto
import com.cirava.contract.v1.WireHeaders
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import java.time.DayOfWeek
import java.time.Instant
import java.time.MonthDay
import java.time.ZoneId

/**
 * The circle's planner through Cirava's backend (docs/adr/0044).
 *
 * The conversion is where the phase's privacy line is kept: a venue's coordinate crosses,
 * because an attendee has to be able to navigate to the address on the invitation, and
 * nothing else geographic does. A row the app cannot read is dropped rather than shown
 * half-formed, because a gathering with a broken time is worse than one that is absent.
 */
class BackendPlannerGateway(
    private val baseUrl: String,
    private val session: SessionAccess,
    private val client: HttpClient = KtorIdentityApi.defaultClient()
) : PlannerGateway {

    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true }

    // ---- gatherings -------------------------------------------------------------------------------

    override suspend fun calendar(circleId: CircleId, from: Instant, to: Instant): PlannerOutcome<List<GatheringView>> =
        read(CalendarResponse.serializer(), "/v1/circles/${circleId.value}/calendar?from=$from&to=$to") { body ->
            val occurrences = body.occurrences.groupBy({ it.gatheringId }, { it.startsAt })
            body.gatherings.mapNotNull { it.toView(occurrences[it.gatheringId].orEmpty()) }
        }

    override suspend fun gathering(gatheringId: GatheringId): PlannerOutcome<GatheringView> =
        read(GatheringResponse.serializer(), "/v1/gatherings/${gatheringId.value}") { body ->
            body.gathering.toView(emptyList()) ?: return@read null
        }

    override suspend fun attendees(gatheringId: GatheringId): PlannerOutcome<List<AttendeeArrival>> =
        read(AttendeesResponse.serializer(), "/v1/gatherings/${gatheringId.value}/attendees") { body ->
            body.attendees.mapNotNull { dto ->
                runCatching {
                    AttendeeArrival(
                        accountId = AccountId(dto.accountId),
                        rsvp = Rsvp.valueOf(dto.rsvp),
                        state = ArrivalState.valueOf(dto.arrival),
                        // An ETA belongs only to somebody actually on their way; the domain refuses
                        // any other pairing, so a malformed row is dropped rather than shown.
                        eta = null
                    )
                }.getOrNull()
            }
        }

    override suspend fun createGathering(
        circleId: CircleId,
        gathering: Gathering,
        invite: List<AccountId>
    ): PlannerOutcome<GatheringView> {
        val body = CreateGatheringRequest(
            gatheringId = gathering.id.value,
            title = gathering.title,
            notes = gathering.notes,
            startsAt = gathering.window.startsAt,
            endsAt = gathering.window.endsAt,
            zone = gathering.window.zone.id,
            allDay = gathering.window.allDay,
            venue = gathering.venue?.toDto(),
            recurrence = gathering.recurrence?.toDto(),
            visibility = gathering.visibility.name,
            invite = invite.map { it.value }
        )
        return write("/v1/circles/${circleId.value}/gatherings", CreateGatheringRequest.serializer(), body)
    }

    override suspend fun updateGathering(
        gatheringId: GatheringId,
        title: String?,
        notes: String?,
        window: TimeWindow?,
        venue: Venue?,
        ifUnchangedSince: Instant?,
        clearVenue: Boolean
    ): PlannerOutcome<GatheringView> {
        val body = UpdateGatheringRequest(
            title = title, notes = notes,
            startsAt = window?.startsAt, endsAt = window?.endsAt, zone = window?.zone?.id, allDay = window?.allDay,
            venue = venue?.toDto(), clearVenue = clearVenue, ifUnchangedSince = ifUnchangedSince
        )
        return write("/v1/gatherings/${gatheringId.value}", UpdateGatheringRequest.serializer(), body)
    }

    override suspend fun cancelGathering(gatheringId: GatheringId): PlannerOutcome<GatheringView> =
        call(GatheringResponse.serializer(), { access -> client.delete(url("/v1/gatherings/${gatheringId.value}")) { bearer(access) } }) { body ->
            body.gathering.toView(emptyList())
        }

    override suspend fun respond(gatheringId: GatheringId, answer: Rsvp, shareArrival: Boolean): PlannerOutcome<GatheringView> =
        write(
            "/v1/gatherings/${gatheringId.value}/rsvp",
            RespondToGatheringRequest.serializer(),
            RespondToGatheringRequest(answer.name, shareArrival)
        )

    override suspend fun invite(gatheringId: GatheringId, accounts: List<AccountId>): PlannerOutcome<GatheringView> =
        write("/v1/gatherings/${gatheringId.value}/invite", InviteRequest.serializer(), InviteRequest(accounts.map { it.value }))

    // ---- tasks ------------------------------------------------------------------------------------

    override suspend fun tasks(circleId: CircleId): PlannerOutcome<List<Task>> =
        read(TasksResponse.serializer(), "/v1/circles/${circleId.value}/tasks") { it.tasks.mapNotNull { dto -> dto.toTask() } }

    override suspend fun createTask(circleId: CircleId, task: Task): PlannerOutcome<Task> {
        val body = CreateTaskRequest(
            taskId = task.id.value, title = task.title, notes = task.notes,
            assignKind = task.assignment.kindName(),
            assignee = (task.assignment as? Assignment.Member)?.accountId?.value,
            dueAt = task.dueAt, gatheringId = task.gatheringId?.value
        )
        return post(TaskResponse.serializer(), "/v1/circles/${circleId.value}/tasks", CreateTaskRequest.serializer(), body) { it.task.toTask() }
    }

    override suspend fun setTaskCompleted(taskId: TaskId, completed: Boolean): PlannerOutcome<Task> =
        call(TaskResponse.serializer(), { access ->
            if (completed) client.post(url("/v1/tasks/${taskId.value}/complete")) { bearer(access) }
            else client.delete(url("/v1/tasks/${taskId.value}/complete")) { bearer(access) }
        }) { it.task.toTask() }

    override suspend fun assignTask(taskId: TaskId, assignment: Assignment): PlannerOutcome<Task> =
        post(
            TaskResponse.serializer(), "/v1/tasks/${taskId.value}", UpdateTaskRequest.serializer(),
            UpdateTaskRequest(assignKind = assignment.kindName(), assignee = (assignment as? Assignment.Member)?.accountId?.value)
        ) { it.task.toTask() }

    override suspend fun deleteTask(taskId: TaskId): PlannerOutcome<Unit> =
        unit { access -> client.delete(url("/v1/tasks/${taskId.value}")) { bearer(access) } }

    // ---- shopping ---------------------------------------------------------------------------------

    override suspend fun shoppingLists(circleId: CircleId): PlannerOutcome<List<ShoppingList>> =
        read(ShoppingListsResponse.serializer(), "/v1/circles/${circleId.value}/shopping") { body ->
            body.lists.mapNotNull { it.toList(circleId) }
        }

    override suspend fun createShoppingList(circleId: CircleId, list: ShoppingList): PlannerOutcome<ShoppingList> =
        post(
            ShoppingListDto.serializer(), "/v1/circles/${circleId.value}/shopping",
            CreateShoppingListRequest.serializer(), CreateShoppingListRequest(list.id.value, list.title)
        ) { it.toList(circleId) }

    override suspend fun renameShoppingList(listId: ShoppingListId, title: String): PlannerOutcome<Unit> =
        post(ShoppingListDto.serializer(), "/v1/shopping/${listId.value}", UpdateShoppingListRequest.serializer(), UpdateShoppingListRequest(title)) { }

    override suspend fun deleteShoppingList(listId: ShoppingListId): PlannerOutcome<Unit> =
        unit { access -> client.delete(url("/v1/shopping/${listId.value}")) { bearer(access) } }

    override suspend fun shoppingItems(listId: ShoppingListId): PlannerOutcome<List<ShoppingItem>> =
        read(ShoppingItemsResponse.serializer(), "/v1/shopping/${listId.value}/items") { body ->
            body.items.mapNotNull { it.toItem() }
        }

    override suspend fun addShoppingItem(listId: ShoppingListId, item: ShoppingItem): PlannerOutcome<ShoppingItem> {
        val body = CreateShoppingItemRequest(
            itemId = item.id.value, name = item.name, quantity = item.quantity, notes = item.notes,
            category = item.category, assignKind = item.assignment.kindName(),
            assignee = (item.assignment as? Assignment.Member)?.accountId?.value
        )
        return post(ShoppingItemDto.serializer(), "/v1/shopping/${listId.value}/items", CreateShoppingItemRequest.serializer(), body) { it.toItem() }
    }

    override suspend fun setItemCompleted(itemId: ShoppingItemId, completed: Boolean): PlannerOutcome<ShoppingItem> =
        post(
            ShoppingItemDto.serializer(), "/v1/shopping-items/${itemId.value}",
            UpdateShoppingItemRequest.serializer(), UpdateShoppingItemRequest(completed = completed)
        ) { it.toItem() }

    override suspend fun removeShoppingItem(itemId: ShoppingItemId): PlannerOutcome<Unit> =
        unit { access -> client.delete(url("/v1/shopping-items/${itemId.value}")) { bearer(access) } }

    override suspend fun removeBirthday(birthdayId: BirthdayId): PlannerOutcome<Unit> =
        unit { access -> client.delete(url("/v1/birthdays/${birthdayId.value}")) { bearer(access) } }

    override suspend fun removeAnnouncement(announcementId: AnnouncementId): PlannerOutcome<Unit> =
        unit { access -> client.delete(url("/v1/announcements/${announcementId.value}")) { bearer(access) } }

    // ---- birthdays and announcements ------------------------------------------------------------------

    override suspend fun birthdays(circleId: CircleId): PlannerOutcome<List<Birthday>> =
        read(BirthdaysResponse.serializer(), "/v1/circles/${circleId.value}/birthdays") { body ->
            body.birthdays.mapNotNull { it.toBirthday() }
        }

    override suspend fun addBirthday(circleId: CircleId, birthday: Birthday): PlannerOutcome<Birthday> {
        val subject = birthday.subject
        val body = CreateBirthdayRequest(
            birthdayId = birthday.id.value,
            subjectAccount = (subject as? BirthdaySubject.Member)?.accountId?.value,
            subjectName = (subject as? BirthdaySubject.Person)?.name,
            month = birthday.day.monthValue, day = birthday.day.dayOfMonth, year = birthday.year,
            note = birthday.note, remind = birthday.remind
        )
        return post(BirthdayDto.serializer(), "/v1/circles/${circleId.value}/birthdays", CreateBirthdayRequest.serializer(), body) { it.toBirthday() }
    }

    override suspend fun announcements(circleId: CircleId): PlannerOutcome<List<Announcement>> =
        read(AnnouncementsResponse.serializer(), "/v1/circles/${circleId.value}/announcements") { body ->
            body.announcements.mapNotNull { it.toAnnouncement() }
        }

    override suspend fun postAnnouncement(circleId: CircleId, announcement: Announcement): PlannerOutcome<Announcement> =
        post(
            AnnouncementDto.serializer(), "/v1/circles/${circleId.value}/announcements",
            CreateAnnouncementRequest.serializer(),
            CreateAnnouncementRequest(announcement.id.value, announcement.body, announcement.expiresAt)
        ) { it.toAnnouncement() }

    // ---- plumbing ----------------------------------------------------------------------------------

    private fun url(path: String) = baseUrl.trimEnd('/') + path

    private fun HttpRequestBuilder.bearer(access: Secret) {
        header(WireHeaders.AUTHORIZATION, "Bearer " + access.expose())
    }

    private suspend fun <B, T> read(serializer: KSerializer<B>, path: String, map: (B) -> T?): PlannerOutcome<T> =
        call(serializer, { access -> client.get(url(path)) { bearer(access) } }, map)

    private suspend fun <B : Any> write(path: String, serializer: KSerializer<B>, body: B): PlannerOutcome<GatheringView> =
        post(GatheringResponse.serializer(), path, serializer, body) { it.gathering.toView(emptyList()) }

    private suspend fun <B : Any, R, T> post(
        responseSerializer: KSerializer<R>,
        path: String,
        bodySerializer: KSerializer<B>,
        body: B,
        map: (R) -> T?
    ): PlannerOutcome<T> = call(responseSerializer, { access ->
        client.post(url(path)) {
            bearer(access); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(bodySerializer, body))
        }
    }, map)

    private suspend fun <B, T> call(
        serializer: KSerializer<B>,
        request: suspend (Secret) -> HttpResponse,
        map: (B) -> T?
    ): PlannerOutcome<T> {
        val outcome = session.withAccess { access ->
            val response = try {
                request(access)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@withAccess ApiResult.Unreachable(e)
            }
            if (!response.status.isSuccess()) return@withAccess ApiResult.Ok(PlannerOutcome.Err(response.toError()))
            val mapped = try {
                map(json.decodeFromString(serializer, response.bodyAsText()))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A body Cirava cannot read is the service's failure, not an empty planner: saying
                // "nothing is happening" when the answer is unknown would be the wrong lie.
                null
            }
            ApiResult.Ok(
                if (mapped == null) PlannerOutcome.Err(PlannerError.Unavailable) else PlannerOutcome.Ok(mapped)
            )
        }
        return outcome.orError()
    }

    private suspend fun unit(request: suspend (Secret) -> HttpResponse): PlannerOutcome<Unit> {
        val outcome = session.withAccess { access ->
            val response = try {
                request(access)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@withAccess ApiResult.Unreachable(e)
            }
            ApiResult.Ok(
                if (response.status.isSuccess()) PlannerOutcome.Ok(Unit) else PlannerOutcome.Err(response.toError())
            )
        }
        return outcome.orError()
    }

    private fun <T> AccountOutcome<PlannerOutcome<T>>.orError(): PlannerOutcome<T> = when (this) {
        is AccountOutcome.Ok -> value
        AccountOutcome.Offline -> PlannerOutcome.Err(PlannerError.NoNetwork)
        AccountOutcome.SignedOut -> PlannerOutcome.Err(PlannerError.NotAuthorized)
        is AccountOutcome.Failed -> PlannerOutcome.Err(PlannerError.Unavailable)
    }

    private fun HttpResponse.toError(): PlannerError = when (status.value) {
        401, 403 -> PlannerError.NotAuthorized
        404 -> PlannerError.NotFound
        409 -> PlannerError.Conflict
        400 -> PlannerError.Rejected
        else -> PlannerError.Unavailable
    }

    // ---- conversions --------------------------------------------------------------------------------

    private fun Assignment.kindName(): String = when (this) {
        is Assignment.Member -> com.cirava.contract.v1.Assignments.MEMBER
        Assignment.WholeCircle -> com.cirava.contract.v1.Assignments.WHOLE_CIRCLE
        Assignment.Unassigned -> com.cirava.contract.v1.Assignments.UNASSIGNED
    }

    private fun assignmentOf(kind: String, assignee: String?): Assignment = when (kind) {
        com.cirava.contract.v1.Assignments.MEMBER -> assignee?.let { Assignment.Member(AccountId(it)) } ?: Assignment.Unassigned
        com.cirava.contract.v1.Assignments.WHOLE_CIRCLE -> Assignment.WholeCircle
        else -> Assignment.Unassigned
    }

    private fun Venue.toDto() = VenueDto(label, coordinate.latitude, coordinate.longitude, address, source.name)

    private fun Recurrence.toDto() = RecurrenceDto(freq.name, interval, byWeekday.map { it.value }.sorted(), until, count)

    /** A row the app cannot make sense of is dropped: a gathering with a broken time is worse than one that is absent. */
    private fun GatheringDto.toView(occurrences: List<Instant>): GatheringView? = runCatching {
        GatheringView(
            gathering = Gathering(
                id = GatheringId(gatheringId), circleId = CircleId(circleId), host = AccountId(host),
                title = title, notes = notes,
                window = TimeWindow(startsAt, endsAt, GatheringZones.read(zone, ZoneId.systemDefault()), allDay),
                venue = venue?.let {
                    Venue(it.label, Coordinate(it.latitude, it.longitude), it.address, VenueSource.valueOf(it.source))
                },
                lifecycle = GatheringLifecycle.valueOf(lifecycle),
                visibility = GatheringVisibility.valueOf(visibility),
                recurrence = recurrence?.let { r ->
                    Recurrence(
                        RecurrenceFrequency.valueOf(r.freq), r.interval,
                        r.byWeekday.mapNotNull { d -> runCatching { DayOfWeek.of(d) }.getOrNull() }.toSet(),
                        r.until, r.count
                    )
                },
                createdAt = createdAt, updatedAt = updatedAt, cancelledAt = cancelledAt
            ),
            myRsvp = myRsvp?.let { runCatching { Rsvp.valueOf(it) }.getOrNull() },
            summary = RsvpSummary(rsvp.going, rsvp.maybe, rsvp.declined, rsvp.pending),
            occurrences = occurrences.sorted(),
            sharingArrival = sharingArrival
        )
    }.getOrNull()

    private fun TaskDto.toTask(): Task? = runCatching {
        Task(
            id = TaskId(taskId), circleId = CircleId(circleId), creator = AccountId(creator),
            title = title, notes = notes, assignment = assignmentOf(assignKind, assignee),
            dueAt = dueAt, state = TaskState.valueOf(state),
            completedBy = completedBy?.let { AccountId(it) }, completedAt = completedAt,
            gatheringId = gatheringId?.let { GatheringId(it) },
            createdAt = createdAt, updatedAt = updatedAt
        )
    }.getOrNull()

    private fun ShoppingListDto.toList(circleId: CircleId): ShoppingList? = runCatching {
        ShoppingList(
            id = ShoppingListId(listId), circleId = circleId, creator = AccountId(creator),
            title = title, archived = archived, createdAt = createdAt, updatedAt = updatedAt
        )
    }.getOrNull()

    private fun ShoppingItemDto.toItem(): ShoppingItem? = runCatching {
        ShoppingItem(
            id = ShoppingItemId(itemId), listId = ShoppingListId(listId), name = name,
            quantity = quantity, notes = notes, category = category,
            assignment = assignmentOf(assignKind, assignee),
            completedBy = completedBy?.let { AccountId(it) }, completedAt = completedAt,
            addedBy = AccountId(addedBy), createdAt = createdAt, updatedAt = updatedAt
        )
    }.getOrNull()

    private fun BirthdayDto.toBirthday(): Birthday? = runCatching {
        Birthday(
            id = BirthdayId(birthdayId), circleId = CircleId(circleId),
            subject = subjectAccount?.let { BirthdaySubject.Member(AccountId(it)) }
                ?: BirthdaySubject.Person(subjectName!!),
            day = MonthDay.of(month, day), year = year, note = note, remind = remind,
            addedBy = AccountId(addedBy), createdAt = Instant.EPOCH, updatedAt = Instant.EPOCH
        )
    }.getOrNull()

    private fun AnnouncementDto.toAnnouncement(): Announcement? = runCatching {
        Announcement(AnnouncementId(announcementId), CircleId(circleId), AccountId(author), body, postedAt, expiresAt)
    }.getOrNull()
}
