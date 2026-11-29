package com.cirava.backend.api

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.planner.Announcement
import com.cirava.app.domain.planner.AnnouncementId
import com.cirava.app.domain.planner.Assignment
import com.cirava.app.domain.planner.Birthday
import com.cirava.app.domain.planner.BirthdayId
import com.cirava.app.domain.planner.BirthdaySubject
import com.cirava.app.domain.planner.Gathering
import com.cirava.app.domain.planner.GatheringId
import com.cirava.app.domain.planner.GatheringVisibility
import com.cirava.app.domain.planner.Recurrence
import com.cirava.app.domain.planner.RecurrenceFrequency
import com.cirava.app.domain.planner.Rsvp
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
import com.cirava.backend.Backend
import com.cirava.backend.auth.actor
import com.cirava.backend.auth.authenticated
import com.cirava.backend.planner.GatheringView
import com.cirava.backend.planner.PlannerFailure
import com.cirava.backend.planner.PlannerOutcome
import com.cirava.contract.v1.AnnouncementDto
import com.cirava.contract.v1.AnnouncementsResponse
import com.cirava.contract.v1.AttendeeDto
import com.cirava.contract.v1.AttendeesResponse
import com.cirava.contract.v1.BirthdayDto
import com.cirava.contract.v1.BirthdaysResponse
import com.cirava.contract.v1.CalendarResponse
import com.cirava.contract.v1.CircleReasons
import com.cirava.contract.v1.CreateAnnouncementRequest
import com.cirava.contract.v1.CreateBirthdayRequest
import com.cirava.contract.v1.CreateGatheringRequest
import com.cirava.contract.v1.CreateShoppingItemRequest
import com.cirava.contract.v1.CreateShoppingListRequest
import com.cirava.contract.v1.CreateTaskRequest
import com.cirava.contract.v1.GatheringDto
import com.cirava.contract.v1.GatheringResponse
import com.cirava.contract.v1.InviteRequest
import com.cirava.contract.v1.OccurrenceDto
import com.cirava.contract.v1.PlannerChangeKinds
import com.cirava.contract.v1.PlannerLimits
import com.cirava.contract.v1.PlannerReasons
import com.cirava.contract.v1.RecurrenceDto
import com.cirava.contract.v1.RespondToGatheringRequest
import com.cirava.contract.v1.RsvpSummaryDto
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
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.http.ContentType
import io.ktor.http.contentType as _unusedContentType
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.UUID

/**
 * Planner routes (docs/adr/0044). Everything is authenticated, rate-limited per account, and
 * read through a **bounded** window — there is no endpoint that returns a circle's whole
 * planner, because that is the read that becomes slow and expensive first.
 *
 * Nothing here logs a request body. A gathering's title, an announcement's words and a venue's
 * address are the circle's own, and the access log carries only a path and a status.
 */
fun Route.plannerRoutes(backend: Backend) {
    val sessions = backend.sessions
    val limiter = backend.rateLimiter
    val planner = backend.planner
    val hub = backend.realtime
    val writePolicy = RateLimitPolicy("planner-write", 240, Duration.ofMinutes(10))
    val readPolicy = RateLimitPolicy("planner-read", 300, Duration.ofMinutes(10))
    val bySubject: (ApplicationCall) -> String = { it.attributes[ActorKeyAttribute] }

    authenticated(sessions) {
        route("/circles/{circleId}") {
            rateLimited(limiter, readPolicy, bySubject) {
                get("/calendar") {
                    val actor = call.actor
                    val circleId = circleParam(call)
                    val from = instantParam(call, "from") ?: throw ApiException(ErrorCode.ValidationFailed, "A calendar needs a window: pass from and to.")
                    val to = instantParam(call, "to") ?: throw ApiException(ErrorCode.ValidationFailed, "A calendar needs a window: pass from and to.")
                    val views = planner.calendar(actor.accountId, circleId, from, to).unwrap()
                    call.respond(
                        CalendarResponse(
                            circleId = circleId.toString(),
                            gatherings = views.map { it.toDto() },
                            occurrences = views.flatMap { v -> v.occurrences.map { OccurrenceDto(v.gathering.id.value, it, occurrenceEnd(v, it)) } },
                            serverTime = backend.clock.instant()
                        )
                    )
                }
                get("/tasks") {
                    val actor = call.actor
                    val circleId = circleParam(call)
                    val tasks = planner.tasks(actor.accountId, circleId).unwrap()
                    call.respond(TasksResponse(circleId.toString(), tasks.map { it.toDto() }, backend.clock.instant()))
                }
                get("/shopping") {
                    val actor = call.actor
                    val circleId = circleParam(call)
                    val lists = planner.lists(actor.accountId, circleId).unwrap()
                    call.respond(ShoppingListsResponse(circleId.toString(), lists.map { it.toDto() }, backend.clock.instant()))
                }
                get("/birthdays") {
                    val actor = call.actor
                    val circleId = circleParam(call)
                    val birthdays = planner.birthdays(actor.accountId, circleId).unwrap()
                    call.respond(BirthdaysResponse(circleId.toString(), birthdays.map { it.toDto() }, backend.clock.instant()))
                }
                get("/announcements") {
                    val actor = call.actor
                    val circleId = circleParam(call)
                    val announcements = planner.announcements(actor.accountId, circleId).unwrap()
                    call.respond(AnnouncementsResponse(circleId.toString(), announcements.map { it.toDto() }, backend.clock.instant()))
                }
            }

            rateLimited(limiter, writePolicy, bySubject) {
                post("/gatherings") {
                    val actor = call.actor
                    backend.requireTerms(actor.accountId)
                    val circleId = circleParam(call)
                    val request = decode(CreateGatheringRequest.serializer(), call.receiveText())
                    val draft = request.toGathering(circleId, actor.accountId, backend.clock.instant())
                    val result = planner.createGathering(
                        actor.accountId, circleId, draft, request.invite.mapNotNull { uuid(it) }
                    ).unwrap()
                    hub.publishPlanner(result.circleId, result.recipients, PlannerChangeKinds.GATHERING, result.value.gathering.id.value)
                    call.respond(HttpStatusCode.Created, GatheringResponse(result.value.toDto(), backend.clock.instant()))
                }
                post("/tasks") {
                    val actor = call.actor
                    backend.requireTerms(actor.accountId)
                    val circleId = circleParam(call)
                    val request = decode(CreateTaskRequest.serializer(), call.receiveText())
                    val draft = request.toTask(circleId, actor.accountId, backend.clock.instant())
                    val result = planner.createTask(actor.accountId, circleId, draft).unwrap()
                    hub.publishPlanner(result.circleId, result.recipients, PlannerChangeKinds.TASK, result.value.id.value)
                    call.respond(HttpStatusCode.Created, TaskResponse(result.value.toDto(), backend.clock.instant()))
                }
                post("/shopping") {
                    val actor = call.actor
                    backend.requireTerms(actor.accountId)
                    val circleId = circleParam(call)
                    val request = decode(CreateShoppingListRequest.serializer(), call.receiveText())
                    val now = backend.clock.instant()
                    val draft = ShoppingList(
                        id = ShoppingListId(request.listId), circleId = CircleId(circleId.toString()),
                        creator = AccountId(actor.accountId.toString()), title = request.title,
                        createdAt = now, updatedAt = now
                    )
                    val result = planner.createList(actor.accountId, circleId, draft).unwrap()
                    hub.publishPlanner(result.circleId, result.recipients, PlannerChangeKinds.SHOPPING_LIST, result.value.id.value)
                    call.respond(HttpStatusCode.Created, result.value.toDto())
                }
                post("/birthdays") {
                    val actor = call.actor
                    backend.requireTerms(actor.accountId)
                    val circleId = circleParam(call)
                    val request = decode(CreateBirthdayRequest.serializer(), call.receiveText())
                    val draft = request.toBirthday(circleId, actor.accountId, backend.clock.instant())
                    val result = planner.addBirthday(actor.accountId, circleId, draft).unwrap()
                    hub.publishPlanner(result.circleId, result.recipients, PlannerChangeKinds.BIRTHDAY, result.value.id.value)
                    call.respond(HttpStatusCode.Created, result.value.toDto())
                }
                post("/announcements") {
                    val actor = call.actor
                    backend.requireTerms(actor.accountId)
                    val circleId = circleParam(call)
                    val request = decode(CreateAnnouncementRequest.serializer(), call.receiveText())
                    val now = backend.clock.instant()
                    val draft = Announcement(
                        id = AnnouncementId(request.announcementId), circleId = CircleId(circleId.toString()),
                        author = AccountId(actor.accountId.toString()), body = request.body,
                        postedAt = now, expiresAt = request.expiresAt
                    )
                    val result = planner.postAnnouncement(actor.accountId, circleId, draft).unwrap()
                    hub.publishPlanner(result.circleId, result.recipients, PlannerChangeKinds.ANNOUNCEMENT, result.value.id.value)
                    call.respond(HttpStatusCode.Created, result.value.toDto())
                }
            }
        }

        route("/gatherings/{gatheringId}") {
            rateLimited(limiter, readPolicy, bySubject) {
                get {
                    val actor = call.actor
                    val view = planner.gathering(actor.accountId, gatheringParam(call)).unwrap()
                    call.respond(GatheringResponse(view.toDto(), backend.clock.instant()))
                }
                get("/attendees") {
                    val actor = call.actor
                    val id = gatheringParam(call)
                    val lines = planner.attendees(actor.accountId, id).unwrap()
                    call.respond(
                        AttendeesResponse(
                            id.toString(),
                            lines.map { AttendeeDto(it.accountId.value, it.rsvp.name, it.state.name, it.eta?.arrivalAt) },
                            backend.clock.instant()
                        )
                    )
                }
            }
            rateLimited(limiter, writePolicy, bySubject) {
                post {
                    val actor = call.actor
                    backend.requireTerms(actor.accountId)
                    val id = gatheringParam(call)
                    val request = decode(UpdateGatheringRequest.serializer(), call.receiveText())
                    val result = planner.updateGathering(actor.accountId, id, request.ifUnchangedSince) { it.applying(request) }.unwrap()
                    hub.publishPlanner(result.circleId, result.recipients, PlannerChangeKinds.GATHERING, id.toString())
                    call.respond(GatheringResponse(result.value.toDto(), backend.clock.instant()))
                }
                delete {
                    val actor = call.actor
                    val id = gatheringParam(call)
                    val result = planner.cancelGathering(actor.accountId, id).unwrap()
                    hub.publishPlanner(result.circleId, result.recipients, PlannerChangeKinds.GATHERING_CANCELLED, id.toString())
                    call.respond(GatheringResponse(result.value.toDto(), backend.clock.instant()))
                }
                post("/rsvp") {
                    val actor = call.actor
                    val id = gatheringParam(call)
                    val request = decode(RespondToGatheringRequest.serializer(), call.receiveText())
                    val answer = runCatching { Rsvp.valueOf(request.rsvp) }.getOrNull()
                        ?: throw ApiException(ErrorCode.ValidationFailed, "That is not an answer.")
                    val result = planner.respond(actor.accountId, id, answer, request.shareArrival).unwrap()
                    hub.publishPlanner(result.circleId, result.recipients, PlannerChangeKinds.RSVP, id.toString())
                    call.respond(GatheringResponse(result.value.toDto(), backend.clock.instant()))
                }
                post("/invite") {
                    val actor = call.actor
                    val id = gatheringParam(call)
                    val request = decode(InviteRequest.serializer(), call.receiveText())
                    val result = planner.invite(actor.accountId, id, request.accounts.mapNotNull { uuid(it) }).unwrap()
                    hub.publishPlanner(result.circleId, result.recipients, PlannerChangeKinds.GATHERING, id.toString())
                    call.respond(GatheringResponse(result.value.toDto(), backend.clock.instant()))
                }
            }
        }

        route("/tasks/{taskId}") {
            rateLimited(limiter, writePolicy, bySubject) {
                post {
                    val actor = call.actor
                    backend.requireTerms(actor.accountId)
                    val id = taskParam(call)
                    val request = decode(UpdateTaskRequest.serializer(), call.receiveText())
                    val result = planner.updateTask(actor.accountId, id, request.ifUnchangedSince) { it.applying(request) }.unwrap()
                    hub.publishPlanner(result.circleId, result.recipients, PlannerChangeKinds.TASK, id.toString())
                    call.respond(TaskResponse(result.value.toDto(), backend.clock.instant()))
                }
                post("/complete") {
                    val actor = call.actor
                    val id = taskParam(call)
                    val result = planner.completeTask(actor.accountId, id, completed = true).unwrap()
                    hub.publishPlanner(result.circleId, result.recipients, PlannerChangeKinds.TASK, id.toString())
                    call.respond(TaskResponse(result.value.toDto(), backend.clock.instant()))
                }
                delete("/complete") {
                    val actor = call.actor
                    val id = taskParam(call)
                    val result = planner.completeTask(actor.accountId, id, completed = false).unwrap()
                    hub.publishPlanner(result.circleId, result.recipients, PlannerChangeKinds.TASK, id.toString())
                    call.respond(TaskResponse(result.value.toDto(), backend.clock.instant()))
                }
                delete {
                    val actor = call.actor
                    val id = taskParam(call)
                    val result = planner.deleteTask(actor.accountId, id).unwrap()
                    hub.publishPlanner(result.circleId, result.recipients, PlannerChangeKinds.TASK, id.toString())
                    call.respond(HttpStatusCode.NoContent)
                }
            }
        }

        route("/shopping/{listId}") {
            rateLimited(limiter, readPolicy, bySubject) {
                get("/items") {
                    val actor = call.actor
                    val id = listParam(call)
                    val items = planner.items(actor.accountId, id).unwrap()
                    call.respond(ShoppingItemsResponse(id.toString(), items.map { it.toDto() }, backend.clock.instant()))
                }
            }
            rateLimited(limiter, writePolicy, bySubject) {
                post("/items") {
                    val actor = call.actor
                    backend.requireTerms(actor.accountId)
                    val id = listParam(call)
                    val request = decode(CreateShoppingItemRequest.serializer(), call.receiveText())
                    val now = backend.clock.instant()
                    val draft = ShoppingItem(
                        id = ShoppingItemId(request.itemId), listId = ShoppingListId(id.toString()), name = request.name,
                        quantity = request.quantity, notes = request.notes, category = request.category,
                        assignment = assignmentOf(request.assignKind, request.assignee),
                        addedBy = AccountId(actor.accountId.toString()), createdAt = now, updatedAt = now
                    )
                    val result = planner.addItem(actor.accountId, id, draft).unwrap()
                    hub.publishPlanner(result.circleId, result.recipients, PlannerChangeKinds.SHOPPING_ITEM, result.value.id.value)
                    call.respond(HttpStatusCode.Created, result.value.toDto())
                }
                post {
                    val actor = call.actor
                    backend.requireTerms(actor.accountId)
                    val id = listParam(call)
                    val request = decode(UpdateShoppingListRequest.serializer(), call.receiveText())
                    val result = planner.renameList(actor.accountId, id, request.title).unwrap()
                    hub.publishPlanner(result.circleId, result.recipients, PlannerChangeKinds.SHOPPING_LIST, id.toString())
                    call.respond(result.value.toDto())
                }
                delete {
                    val actor = call.actor
                    val id = listParam(call)
                    planner.deleteList(actor.accountId, id).unwrap()?.let { result ->
                        hub.publishPlanner(result.circleId, result.recipients, PlannerChangeKinds.SHOPPING_LIST, id.toString())
                    }
                    call.respond(HttpStatusCode.NoContent)
                }
            }
        }

        route("/shopping-items/{itemId}") {
            rateLimited(limiter, writePolicy, bySubject) {
                post {
                    val actor = call.actor
                    val id = itemParam(call)
                    val request = decode(UpdateShoppingItemRequest.serializer(), call.receiveText())
                    val completed = request.completed
                        ?: throw ApiException(ErrorCode.ValidationFailed, "Nothing to change.")
                    val result = planner.setItemCompleted(actor.accountId, id, completed).unwrap()
                    hub.publishPlanner(result.circleId, result.recipients, PlannerChangeKinds.SHOPPING_ITEM, id.toString())
                    call.respond(result.value.toDto())
                }
                delete {
                    val actor = call.actor
                    val id = itemParam(call)
                    planner.removeItem(actor.accountId, id).unwrap()?.let { result ->
                        hub.publishPlanner(result.circleId, result.recipients, PlannerChangeKinds.SHOPPING_ITEM, id.toString())
                    }
                    call.respond(HttpStatusCode.NoContent)
                }
            }
        }

        route("/birthdays/{birthdayId}") {
            rateLimited(limiter, writePolicy, bySubject) {
                delete {
                    val actor = call.actor
                    val id = uuid(call.parameters["birthdayId"]) ?: throw ApiException(ErrorCode.NotFound, "There is no such birthday.")
                    planner.removeBirthday(actor.accountId, id).unwrap()?.let { result ->
                        hub.publishPlanner(result.circleId, result.recipients, PlannerChangeKinds.BIRTHDAY, id.toString())
                    }
                    call.respond(HttpStatusCode.NoContent)
                }
            }
        }

        route("/announcements/{announcementId}") {
            rateLimited(limiter, writePolicy, bySubject) {
                delete {
                    val actor = call.actor
                    val id = uuid(call.parameters["announcementId"]) ?: throw ApiException(ErrorCode.NotFound, "There is no such announcement.")
                    planner.removeAnnouncement(actor.accountId, id).unwrap()?.let { result ->
                        hub.publishPlanner(result.circleId, result.recipients, PlannerChangeKinds.ANNOUNCEMENT, id.toString())
                    }
                    call.respond(HttpStatusCode.NoContent)
                }
            }
        }
    }
}

// ---- parameters ------------------------------------------------------------------------------------

private fun circleParam(call: ApplicationCall): UUID =
    uuid(call.parameters["circleId"]) ?: throw ApiException(ErrorCode.NotFound, "There is no such circle.", reason = CircleReasons.CIRCLE_NOT_FOUND)

private fun gatheringParam(call: ApplicationCall): UUID =
    uuid(call.parameters["gatheringId"]) ?: throw ApiException(ErrorCode.NotFound, "There is no such gathering.", reason = PlannerReasons.GATHERING_NOT_FOUND)

private fun taskParam(call: ApplicationCall): UUID =
    uuid(call.parameters["taskId"]) ?: throw ApiException(ErrorCode.NotFound, "There is no such task.", reason = PlannerReasons.TASK_NOT_FOUND)

private fun listParam(call: ApplicationCall): UUID =
    uuid(call.parameters["listId"]) ?: throw ApiException(ErrorCode.NotFound, "There is no such list.", reason = PlannerReasons.LIST_NOT_FOUND)

private fun itemParam(call: ApplicationCall): UUID =
    uuid(call.parameters["itemId"]) ?: throw ApiException(ErrorCode.NotFound, "There is no such item.", reason = PlannerReasons.ITEM_NOT_FOUND)

private fun instantParam(call: ApplicationCall, name: String): Instant? =
    call.request.queryParameters[name]?.let { runCatching { Instant.parse(it) }.getOrNull() }

private fun uuid(s: String?): UUID? = s?.let { runCatching { UUID.fromString(it) }.getOrNull() }

// ---- outcome mapping -------------------------------------------------------------------------------

private fun <T> PlannerOutcome<T>.unwrap(): T = when (this) {
    is PlannerOutcome.Ok -> value
    is PlannerOutcome.Err -> throw when (val f = failure) {
        is PlannerFailure.NotFound -> ApiException(ErrorCode.NotFound, "That isn't here.", reason = f.reason)
        is PlannerFailure.Invalid -> ApiException(ErrorCode.ValidationFailed, f.message, reason = f.reason)
        is PlannerFailure.Stale -> ApiException(
            ErrorCode.Conflict,
            "Somebody else changed this while you were editing. Open it again to see their version.",
            reason = PlannerReasons.STALE_WRITE
        )
        is PlannerFailure.Denied -> ApiException(ErrorCode.Forbidden, "You can't do that here.", reason = f.reason)
    }
}

// ---- conversions -----------------------------------------------------------------------------------

private fun occurrenceEnd(view: GatheringView, start: Instant): Instant? =
    view.gathering.window.duration()?.let { start.plus(it) }

private fun assignmentOf(kind: String, assignee: String?): Assignment = when (kind) {
    com.cirava.contract.v1.Assignments.MEMBER -> assignee?.let { Assignment.Member(AccountId(it)) } ?: Assignment.Unassigned
    com.cirava.contract.v1.Assignments.WHOLE_CIRCLE -> Assignment.WholeCircle
    else -> Assignment.Unassigned
}

private fun Assignment.kindName(): String = when (this) {
    is Assignment.Member -> com.cirava.contract.v1.Assignments.MEMBER
    Assignment.WholeCircle -> com.cirava.contract.v1.Assignments.WHOLE_CIRCLE
    Assignment.Unassigned -> com.cirava.contract.v1.Assignments.UNASSIGNED
}

private fun GatheringView.toDto(): GatheringDto {
    val g = gathering
    return GatheringDto(
        gatheringId = g.id.value, circleId = g.circleId.value, host = g.host.value, title = g.title, notes = g.notes,
        startsAt = g.window.startsAt, endsAt = g.window.endsAt, zone = g.window.zone.id, allDay = g.window.allDay,
        venue = g.venue?.let { VenueDto(it.label, it.coordinate.latitude, it.coordinate.longitude, it.address, it.source.name) },
        recurrence = g.recurrence?.let { r ->
            RecurrenceDto(r.freq.name, r.interval, r.byWeekday.map { it.value }.sorted(), r.until, r.count)
        },
        lifecycle = g.lifecycle.name, visibility = g.visibility.name,
        createdAt = g.createdAt, updatedAt = g.updatedAt, cancelledAt = g.cancelledAt,
        myRsvp = myRsvp?.name,
        rsvp = RsvpSummaryDto(summary.going, summary.maybe, summary.declined, summary.pending),
        sharingArrival = sharingArrival
    )
}

internal fun Task.toDto() = TaskDto(
    taskId = id.value, circleId = circleId.value, creator = creator.value, title = title, notes = notes,
    assignKind = assignment.kindName(), assignee = (assignment as? Assignment.Member)?.accountId?.value,
    dueAt = dueAt, state = state.name, completedBy = completedBy?.value, completedAt = completedAt,
    gatheringId = gatheringId?.value, createdAt = createdAt, updatedAt = updatedAt
)

private fun ShoppingList.toDto() = ShoppingListDto(id.value, circleId.value, creator.value, title, archived, createdAt, updatedAt)

private fun ShoppingItem.toDto() = ShoppingItemDto(
    itemId = id.value, listId = listId.value, name = name, quantity = quantity, notes = notes, category = category,
    assignKind = assignment.kindName(), assignee = (assignment as? Assignment.Member)?.accountId?.value,
    completedBy = completedBy?.value, completedAt = completedAt,
    addedBy = addedBy.value, createdAt = createdAt, updatedAt = updatedAt
)

private fun Birthday.toDto() = BirthdayDto(
    birthdayId = id.value, circleId = circleId.value,
    subjectAccount = (subject as? BirthdaySubject.Member)?.accountId?.value,
    subjectName = (subject as? BirthdaySubject.Person)?.name,
    month = day.monthValue, day = day.dayOfMonth, year = year, note = note, remind = remind,
    addedBy = addedBy.value
)

private fun Announcement.toDto() = AnnouncementDto(id.value, circleId.value, author.value, body, postedAt, expiresAt)

private fun CreateGatheringRequest.toGathering(circleId: UUID, actor: UUID, now: Instant): Gathering {
    val zoneId = runCatching { ZoneId.of(zone) }.getOrNull()
        ?: throw ApiException(ErrorCode.ValidationFailed, "That is not a time zone.")
    if (title.length > PlannerLimits.MAX_TITLE_LENGTH) throw ApiException(ErrorCode.ValidationFailed, "That title is too long.")
    return runCatching {
        Gathering(
            id = GatheringId(gatheringId), circleId = CircleId(circleId.toString()), host = AccountId(actor.toString()),
            title = title, notes = notes,
            window = TimeWindow(startsAt, endsAt, zoneId, allDay),
            venue = venue?.toVenue(),
            recurrence = recurrence?.toRecurrence(),
            visibility = runCatching { GatheringVisibility.valueOf(visibility) }.getOrDefault(GatheringVisibility.Circle),
            createdAt = now, updatedAt = now
        )
    }.getOrElse { throw ApiException(ErrorCode.ValidationFailed, it.message ?: "That gathering is not valid.") }
}

private fun VenueDto.toVenue() = Venue(
    label = label, coordinate = Coordinate(latitude, longitude), address = address,
    source = runCatching { VenueSource.valueOf(source) }.getOrDefault(VenueSource.MapPoint)
)

private fun RecurrenceDto.toRecurrence() = Recurrence(
    freq = runCatching { RecurrenceFrequency.valueOf(freq) }.getOrElse {
        throw ApiException(ErrorCode.ValidationFailed, "That is not a repeat rule.")
    },
    interval = interval,
    byWeekday = byWeekday.mapNotNull { runCatching { DayOfWeek.of(it) }.getOrNull() }.toSet(),
    until = until,
    count = count
)

private fun Gathering.applying(r: UpdateGatheringRequest): Gathering = copy(
    title = r.title ?: title,
    notes = r.notes ?: notes,
    window = TimeWindow(
        startsAt = r.startsAt ?: window.startsAt,
        // A start sent is the whole "when": no end with it means it has none, as an all-day gathering has not.
        endsAt = if (r.startsAt != null) r.endsAt else r.endsAt ?: window.endsAt,
        zone = r.zone?.let { z -> runCatching { ZoneId.of(z) }.getOrNull() } ?: window.zone,
        allDay = r.allDay ?: window.allDay
    ),
    venue = if (r.clearVenue) null else r.venue?.toVenue() ?: venue,
    visibility = r.visibility?.let { v -> runCatching { GatheringVisibility.valueOf(v) }.getOrNull() } ?: visibility
)

private fun CreateTaskRequest.toTask(circleId: UUID, actor: UUID, now: Instant) = Task(
    id = TaskId(taskId), circleId = CircleId(circleId.toString()), creator = AccountId(actor.toString()),
    title = title, notes = notes, assignment = assignmentOf(assignKind, assignee), dueAt = dueAt,
    gatheringId = gatheringId?.let { GatheringId(it) }, createdAt = now, updatedAt = now
)

private fun Task.applying(r: UpdateTaskRequest): Task = copy(
    title = r.title ?: title,
    notes = r.notes ?: notes,
    assignment = r.assignKind?.let { assignmentOf(it, r.assignee) } ?: assignment,
    dueAt = r.dueAt ?: dueAt,
    state = r.state?.let { s -> runCatching { TaskState.valueOf(s) }.getOrNull() } ?: state
)

private fun CreateBirthdayRequest.toBirthday(circleId: UUID, actor: UUID, now: Instant) = runCatching {
    Birthday(
        id = BirthdayId(birthdayId), circleId = CircleId(circleId.toString()),
        subject = subjectAccount?.let { BirthdaySubject.Member(AccountId(it)) }
            ?: BirthdaySubject.Person(subjectName ?: throw IllegalArgumentException("a birthday needs somebody")),
        day = java.time.MonthDay.of(month, day), year = year, note = note, remind = remind,
        addedBy = AccountId(actor.toString()), createdAt = now, updatedAt = now
    )
}.getOrElse { throw ApiException(ErrorCode.ValidationFailed, it.message ?: "That birthday is not valid.") }

private val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

private fun <T> decode(serializer: kotlinx.serialization.KSerializer<T>, body: String): T = try {
    json.decodeFromString(serializer, body)
} catch (e: kotlinx.serialization.SerializationException) {
    throw ApiException(ErrorCode.ValidationFailed, "The request body is not valid.")
} catch (e: IllegalArgumentException) {
    throw ApiException(ErrorCode.ValidationFailed, "The request body is not valid.")
}
