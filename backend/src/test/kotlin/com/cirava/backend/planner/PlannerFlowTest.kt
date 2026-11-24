package com.cirava.backend.planner

import com.cirava.backend.Backend
import com.cirava.backend.notifications.LocalSinkEmailProvider
import com.cirava.backend.testing.IdentityClient
import com.cirava.backend.testing.IdentityClient.auth
import com.cirava.backend.testing.IdentityClient.parse
import com.cirava.backend.testing.MutableClock
import com.cirava.backend.testing.TestInfra
import com.cirava.contract.v1.AnnouncementsResponse
import com.cirava.contract.v1.Assignments
import com.cirava.contract.v1.ShoppingListsResponse
import com.cirava.contract.v1.UpdateShoppingListRequest
import com.cirava.contract.v1.UpdateTaskRequest
import com.cirava.contract.v1.AttendeesResponse
import com.cirava.contract.v1.BirthdaysResponse
import com.cirava.contract.v1.CreateBirthdayRequest
import com.cirava.contract.v1.CalendarResponse
import com.cirava.contract.v1.CircleMutationResponse
import com.cirava.contract.v1.CreateAnnouncementRequest
import com.cirava.contract.v1.CreateCircleRequest
import com.cirava.contract.v1.CreateGatheringRequest
import com.cirava.contract.v1.CreateInvitationRequest
import com.cirava.contract.v1.CreateInvitationResponse
import com.cirava.contract.v1.CreateShoppingItemRequest
import com.cirava.contract.v1.CreateShoppingListRequest
import com.cirava.contract.v1.CreateTaskRequest
import com.cirava.contract.v1.GatheringResponse
import com.cirava.contract.v1.GatheringVisibilities
import com.cirava.contract.v1.InvitationTokenRequest
import com.cirava.contract.v1.RecurrenceDto
import com.cirava.contract.v1.RespondToGatheringRequest
import com.cirava.contract.v1.RsvpStates
import com.cirava.contract.v1.SessionGrant
import com.cirava.contract.v1.ShoppingItemDto
import com.cirava.contract.v1.ShoppingItemsResponse
import com.cirava.contract.v1.ShoppingListDto
import com.cirava.contract.v1.StartTripRequest
import com.cirava.contract.v1.TaskResponse
import com.cirava.contract.v1.TasksResponse
import com.cirava.contract.v1.TripEtaSources
import com.cirava.contract.v1.UpdateGatheringRequest
import com.cirava.contract.v1.UpdateShoppingItemRequest
import com.cirava.contract.v1.UpdateTripRequest
import com.cirava.contract.v1.VenueDto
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
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.KSerializer
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * The planner end to end (docs/adr/0044).
 *
 * What these check is the product's promises rather than CRUD: that a circle's plans are the
 * circle's, that changing one is the host's, that an invite-only gathering is genuinely
 * invisible, that two people tapping the same checkbox is one completion, and that a stale
 * edit is refused instead of quietly overwriting somebody.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PlannerFlowTest {

    private val sink = LocalSinkEmailProvider()
    private val clock = MutableClock()
    private val backend: Backend = TestInfra.backend(clock, email = sink)
    private val json = IdentityClient.json

    @BeforeEach
    fun clean() { runBlocking { TestInfra.clear(backend.db) }; TestInfra.clearRedis(); sink.clear() }

    @AfterAll
    fun close() = backend.close()

    private fun HttpRequestBuilder.idempotent() = header("Idempotency-Key", UUID.randomUUID().toString())

    private suspend fun <T> HttpClient.mutate(path: String, grant: SessionGrant, serializer: KSerializer<T>? = null, body: T? = null): HttpResponse =
        post(path) { auth(grant); idempotent(); contentType(ContentType.Application.Json); setBody(if (serializer != null && body != null) json.encodeToString(serializer, body) else "{}") }

    private suspend fun signIn(client: HttpClient, name: String) =
        IdentityClient.signIn(client, sink, "$name@example.com", IdentityClient.device("device-plan-$name-1", name)).session

    private suspend fun HttpClient.family(owner: SessionGrant, vararg others: SessionGrant): String {
        val circle = mutate("/v1/circles", owner, CreateCircleRequest.serializer(), CreateCircleRequest("Family", "Permanent"))
            .parse(CircleMutationResponse.serializer()).view.circle.circleId
        for (other in others) {
            val inv = mutate("/v1/circles/$circle/invitations", owner, CreateInvitationRequest.serializer(), CreateInvitationRequest(other.accountId))
                .parse(CreateInvitationResponse.serializer())
            assertEquals(HttpStatusCode.OK, mutate("/v1/invitations/accept", other, InvitationTokenRequest.serializer(), InvitationTokenRequest(inv.token)).status)
        }
        return circle
    }

    private fun draft(
        id: String,
        title: String = "Dinner",
        startsIn: Long = 3_600,
        invite: List<String> = emptyList(),
        visibility: String = GatheringVisibilities.CIRCLE,
        venue: VenueDto? = null,
        recurrence: RecurrenceDto? = null
    ) = CreateGatheringRequest(
        gatheringId = id, title = title, startsAt = clock.instant().plusSeconds(startsIn),
        endsAt = clock.instant().plusSeconds(startsIn + 7_200), zone = "Europe/London",
        venue = venue, recurrence = recurrence, visibility = visibility, invite = invite
    )

    private suspend fun HttpClient.createGathering(grant: SessionGrant, circle: String, body: CreateGatheringRequest): HttpResponse =
        post("/v1/circles/$circle/gatherings") {
            auth(grant); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(CreateGatheringRequest.serializer(), body))
        }

    private suspend fun HttpClient.calendar(grant: SessionGrant, circle: String, days: Long = 7): CalendarResponse {
        val from = clock.instant().minusSeconds(3_600)
        val to = clock.instant().plus(Duration.ofDays(days))
        val r = get("/v1/circles/$circle/calendar?from=$from&to=$to") { auth(grant) }
        assertEquals(HttpStatusCode.OK, r.status, r.bodyAsText())
        return r.parse(CalendarResponse.serializer())
    }

    // ---- gatherings ---------------------------------------------------------------------------------

    @Test
    fun `a gathering is the circle's to see and the host's to change`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val id = UUID.randomUUID().toString()

        assertEquals(HttpStatusCode.Created, client.createGathering(ana, family, draft(id)).status)
        assertEquals(listOf(id), client.calendar(ben, family).gatherings.map { it.gatheringId })

        // Ben can see it and cannot rewrite it.
        val theirs = client.post("/v1/gatherings/$id") {
            auth(ben); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(UpdateGatheringRequest.serializer(), UpdateGatheringRequest(title = "Hijacked")))
        }
        assertEquals(HttpStatusCode.Forbidden, theirs.status, theirs.bodyAsText())

        val mine = client.post("/v1/gatherings/$id") {
            auth(ana); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(UpdateGatheringRequest.serializer(), UpdateGatheringRequest(title = "Late dinner")))
        }
        assertEquals(HttpStatusCode.OK, mine.status, mine.bodyAsText())
        assertEquals("Late dinner", mine.parse(GatheringResponse.serializer()).gathering.title)
    }

    @Test
    fun `an invite-only gathering is invisible to the uninvited, which is what makes a surprise possible`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben"); val cy = signIn(client, "cy")
        val family = client.family(ana, ben, cy)
        val id = UUID.randomUUID().toString()

        assertEquals(
            HttpStatusCode.Created,
            client.createGathering(ana, family, draft(id, title = "Surprise party", visibility = GatheringVisibilities.INVITED_ONLY, invite = listOf(ben.accountId))).status
        )

        assertEquals(listOf(id), client.calendar(ben, family).gatherings.map { it.gatheringId }, "the invitee sees it")
        assertTrue(client.calendar(cy, family).gatherings.isEmpty(), "the guest of honour does not")
        // And fetching it directly reports absence rather than "forbidden", which would itself disclose it.
        assertEquals(HttpStatusCode.NotFound, client.get("/v1/gatherings/$id") { auth(cy) }.status)
    }

    @Test
    fun `only an invitee answers, and the answer is theirs alone`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben"); val cy = signIn(client, "cy")
        val family = client.family(ana, ben, cy)
        val id = UUID.randomUUID().toString()
        client.createGathering(ana, family, draft(id, invite = listOf(ben.accountId)))

        val uninvited = client.rsvp(cy, id, RsvpStates.GOING)
        assertEquals(HttpStatusCode.Forbidden, uninvited.status, uninvited.bodyAsText())

        assertEquals(HttpStatusCode.OK, client.rsvp(ben, id, RsvpStates.GOING).status)
        val seen = client.calendar(ben, family).gatherings.single()
        assertEquals(RsvpStates.GOING, seen.myRsvp)
        assertEquals(1, seen.rsvp.going)
    }

    @Test
    fun `not invited and not yet answered are different answers`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben"); val cy = signIn(client, "cy")
        val family = client.family(ana, ben, cy)
        val id = UUID.randomUUID().toString()
        client.createGathering(ana, family, draft(id, invite = listOf(ben.accountId)))

        assertEquals(RsvpStates.PENDING, client.calendar(ben, family).gatherings.single().myRsvp, "invited, silent")
        assertNull(client.calendar(cy, family).gatherings.single().myRsvp, "never asked")
    }

    @Test
    fun `a cancelled gathering takes no answer and no edit`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val id = UUID.randomUUID().toString()
        client.createGathering(ana, family, draft(id, invite = listOf(ben.accountId)))

        assertEquals(HttpStatusCode.OK, client.delete("/v1/gatherings/$id") { auth(ana) }.status)
        assertEquals(HttpStatusCode.Forbidden, client.rsvp(ben, id, RsvpStates.GOING).status)
        val edit = client.post("/v1/gatherings/$id") {
            auth(ana); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(UpdateGatheringRequest.serializer(), UpdateGatheringRequest(title = "Back on")))
        }
        assertEquals(HttpStatusCode.Forbidden, edit.status, edit.bodyAsText())
    }

    @Test
    fun `a stale edit is refused rather than overwriting somebody else's change`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val family = client.family(ana)
        val id = UUID.randomUUID().toString()
        client.createGathering(ana, family, draft(id))
        val original = client.get("/v1/gatherings/$id") { auth(ana) }.parse(GatheringResponse.serializer()).gathering

        // One editor saves. The clock moves between the two saves, as it would between two people.
        clock.advance(5)
        assertEquals(HttpStatusCode.OK, client.post("/v1/gatherings/$id") {
            auth(ana); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(UpdateGatheringRequest.serializer(), UpdateGatheringRequest(title = "First")))
        }.status)

        // The other saves against the version they opened.
        val stale = client.post("/v1/gatherings/$id") {
            auth(ana); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(UpdateGatheringRequest.serializer(), UpdateGatheringRequest(title = "Second", ifUnchangedSince = original.updatedAt)))
        }
        assertEquals(HttpStatusCode.Conflict, stale.status, stale.bodyAsText())
        assertEquals("First", client.get("/v1/gatherings/$id") { auth(ana) }.parse(GatheringResponse.serializer()).gathering.title)
    }

    @Test
    fun `a retried create is the same gathering, not a second one`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val family = client.family(ana)
        val id = UUID.randomUUID().toString()

        assertEquals(HttpStatusCode.Created, client.createGathering(ana, family, draft(id)).status)
        assertEquals(HttpStatusCode.Created, client.createGathering(ana, family, draft(id)).status)
        assertEquals(1, client.calendar(ana, family).gatherings.size)
    }

    @Test
    fun `a recurring gathering is one row and many occurrences`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val family = client.family(ana)
        val id = UUID.randomUUID().toString()

        assertEquals(
            HttpStatusCode.Created,
            client.createGathering(ana, family, draft(id, recurrence = RecurrenceDto(freq = "Daily", interval = 1))).status
        )

        val calendar = client.calendar(ana, family, days = 5)
        assertEquals(1, calendar.gatherings.size, "one stored gathering")
        assertTrue(calendar.occurrences.size >= 4, "expanded to several occurrences: ${calendar.occurrences.size}")
        assertTrue(calendar.occurrences.all { it.gatheringId == id })
    }

    @Test
    fun `a calendar needs a window, and refuses an unbounded one`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val family = client.family(ana)

        assertEquals(HttpStatusCode.BadRequest, client.get("/v1/circles/$family/calendar") { auth(ana) }.status)
        val from = clock.instant()
        val tooWide = from.plus(Duration.ofDays(400))
        assertEquals(
            HttpStatusCode.BadRequest,
            client.get("/v1/circles/$family/calendar?from=$from&to=$tooWide") { auth(ana) }.status
        )
    }

    @Test
    fun `attending is not being followed there`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val id = UUID.randomUUID().toString()
        client.createGathering(ana, family, draft(id, invite = listOf(ben.accountId)))

        // Going, but not sharing the journey.
        assertEquals(HttpStatusCode.OK, client.rsvp(ben, id, RsvpStates.GOING, shareArrival = false).status)
        val lines = client.get("/v1/gatherings/$id/attendees") { auth(ana) }.parse(AttendeesResponse.serializer())
        val benLine = lines.attendees.single { it.accountId == ben.accountId }
        assertEquals("NotSharing", benLine.arrival, "an attendee who did not share reads as NotSharing")
        assertNull(benLine.etaAt)
    }

    @Test
    fun `a member who is not in the circle cannot be invited`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val stranger = signIn(client, "stranger")
        val family = client.family(ana)

        val attempt = client.createGathering(ana, family, draft(UUID.randomUUID().toString(), invite = listOf(stranger.accountId)))
        assertEquals(HttpStatusCode.Forbidden, attempt.status, attempt.bodyAsText())
    }

    @Test
    fun `a planner read is refused to someone outside the circle`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val stranger = signIn(client, "stranger")
        val family = client.family(ana)
        val from = clock.instant()
        val to = from.plus(Duration.ofDays(7))

        val r = client.get("/v1/circles/$family/calendar?from=$from&to=$to") { auth(stranger) }
        assertTrue(r.status == HttpStatusCode.Forbidden || r.status == HttpStatusCode.NotFound, "expected a refusal, got ${r.status}")
    }

    // ---- tasks and shopping --------------------------------------------------------------------------

    @Test
    fun `anyone in the circle ticks a task off, and twice is once`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val taskId = UUID.randomUUID().toString()

        assertEquals(HttpStatusCode.Created, client.post("/v1/circles/$family/tasks") {
            auth(ana); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(CreateTaskRequest.serializer(), CreateTaskRequest(taskId, "Take the bins out")))
        }.status)

        val first = client.post("/v1/tasks/$taskId/complete") { auth(ben) }
        assertEquals(HttpStatusCode.OK, first.status, first.bodyAsText())
        val done = first.parse(TaskResponse.serializer()).task
        assertEquals("Completed", done.state)
        assertEquals(ben.accountId, done.completedBy)

        // Ana taps the same checkbox a moment later: the completion stands as Ben's.
        val second = client.post("/v1/tasks/$taskId/complete") { auth(ana) }
        assertEquals(HttpStatusCode.OK, second.status)
        assertEquals(ben.accountId, second.parse(TaskResponse.serializer()).task.completedBy)

        assertTrue(client.tasks(ana, family).tasks.isEmpty(), "a completed task leaves the open list")
    }

    @Test
    fun `only the creator or the circle's management changes a task`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val taskId = UUID.randomUUID().toString()
        client.post("/v1/circles/$family/tasks") {
            auth(ben); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(CreateTaskRequest.serializer(), CreateTaskRequest(taskId, "Ben's errand")))
        }

        // Ana owns the circle, so she may manage it; a plain member would not.
        assertEquals(HttpStatusCode.NoContent, client.delete("/v1/tasks/$taskId") { auth(ana) }.status)
    }

    @Test
    fun `a shopping item ticks off once, however many people tap it`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val listId = UUID.randomUUID().toString()
        val itemId = UUID.randomUUID().toString()

        assertEquals(HttpStatusCode.Created, client.post("/v1/circles/$family/shopping") {
            auth(ana); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(CreateShoppingListRequest.serializer(), CreateShoppingListRequest(listId, "Groceries")))
        }.status)
        assertEquals(HttpStatusCode.Created, client.post("/v1/shopping/$listId/items") {
            auth(ana); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(CreateShoppingItemRequest.serializer(), CreateShoppingItemRequest(itemId, "Milk", quantity = "2")))
        }.status)

        val ticked = client.tick(ben, itemId, true)
        assertEquals(ben.accountId, ticked.completedBy)
        // Two people in the same shop must not cancel each other out.
        assertEquals(ben.accountId, client.tick(ana, itemId, true).completedBy)
        // Unticking is the one genuine reversal.
        assertNull(client.tick(ana, itemId, false).completedAt)
    }

    @Test
    fun `a shopping item can be removed by anyone who keeps the list, once, and never by a stranger`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben"); val cai = signIn(client, "cai")
        val family = client.family(ana, ben)
        val listId = UUID.randomUUID().toString()
        val itemId = UUID.randomUUID().toString()
        client.post("/v1/circles/$family/shopping") {
            auth(ana); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(CreateShoppingListRequest.serializer(), CreateShoppingListRequest(listId, "Groceries")))
        }
        client.post("/v1/shopping/$listId/items") {
            auth(ana); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(CreateShoppingItemRequest.serializer(), CreateShoppingItemRequest(itemId, "Milk")))
        }
        // Not in the circle: refused, and the item is still there.
        val stranger = client.delete("/v1/shopping-items/$itemId") { auth(cai) }.status
        assertTrue(stranger == HttpStatusCode.Forbidden || stranger == HttpStatusCode.NotFound, "a stranger is refused: $stranger")
        val items = suspend { client.get("/v1/shopping/$listId/items") { auth(ana) }.parse(ShoppingItemsResponse.serializer()).items.map { it.itemId } }
        assertEquals(listOf(itemId), items())
        // Ben, who did not add it, may still take it off the shared list.
        assertEquals(HttpStatusCode.NoContent, client.delete("/v1/shopping-items/$itemId") { auth(ben) }.status)
        assertEquals(emptyList<String>(), items())
        // Removing again (a replay of a removal queued offline) is not an error.
        assertEquals(HttpStatusCode.NoContent, client.delete("/v1/shopping-items/$itemId") { auth(ben) }.status)
    }

    @Test
    fun `a shopping list is renamed and deleted by anyone who keeps it, with its items, and never by a stranger`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben"); val cai = signIn(client, "cai")
        val family = client.family(ana, ben)
        val listId = UUID.randomUUID().toString(); val itemId = UUID.randomUUID().toString()
        client.post("/v1/circles/$family/shopping") {
            auth(ana); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(CreateShoppingListRequest.serializer(), CreateShoppingListRequest(listId, "Groceries")))
        }
        client.post("/v1/shopping/$listId/items") {
            auth(ana); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(CreateShoppingItemRequest.serializer(), CreateShoppingItemRequest(itemId, "Milk")))
        }
        suspend fun rename(grant: SessionGrant, title: String) = client.post("/v1/shopping/$listId") {
            auth(grant); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(UpdateShoppingListRequest.serializer(), UpdateShoppingListRequest(title)))
        }
        suspend fun titles() = client.get("/v1/circles/$family/shopping") { auth(ana) }.parse(ShoppingListsResponse.serializer()).lists.map { it.title }

        assertTrue(rename(cai, "Mine now").status in setOf(HttpStatusCode.Forbidden, HttpStatusCode.NotFound))
        assertEquals(HttpStatusCode.BadRequest, rename(ben, "   ").status, "a list has a name")
        assertEquals(listOf("Groceries"), titles())
        assertEquals("Weekend", rename(ben, " Weekend ").parse(ShoppingListDto.serializer()).title)
        assertEquals(listOf("Weekend"), titles())

        val refused = client.delete("/v1/shopping/$listId") { auth(cai) }.status
        assertTrue(refused == HttpStatusCode.Forbidden || refused == HttpStatusCode.NotFound, "a stranger is refused: $refused")
        assertEquals(listOf("Weekend"), titles())
        assertEquals(HttpStatusCode.NoContent, client.delete("/v1/shopping/$listId") { auth(ben) }.status)
        assertEquals(emptyList<String>(), titles())
        assertEquals(HttpStatusCode.NotFound, client.get("/v1/shopping/$listId/items") { auth(ana) }.status)
        // A deletion queued offline and replayed is not an error.
        assertEquals(HttpStatusCode.NoContent, client.delete("/v1/shopping/$listId") { auth(ben) }.status)
    }

    @Test
    fun `a task is given only to somebody in the circle, and they are told once`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben"); val cai = signIn(client, "cai")
        val family = client.family(ana, ben)
        suspend fun create(id: String, assignee: String?) = client.post("/v1/circles/$family/tasks") {
            auth(ana); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(CreateTaskRequest.serializer(), CreateTaskRequest(id, "Collect the cake", assignKind = if (assignee == null) Assignments.UNASSIGNED else Assignments.MEMBER, assignee = assignee)))
        }
        suspend fun assign(id: String, kind: String, assignee: String?) = client.post("/v1/tasks/$id") {
            auth(ana); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(UpdateTaskRequest.serializer(), UpdateTaskRequest(assignKind = kind, assignee = assignee)))
        }
        suspend fun told(): List<String> = backend.db.read { tx ->
            tx.query("SELECT payload::text FROM outbox_events WHERE event_type = 'TaskAssigned' ORDER BY created_at") { it.getString(1) }
        }

        assertEquals(HttpStatusCode.Forbidden, create(UUID.randomUUID().toString(), cai.accountId).status, "Cai is not in the circle")
        assertEquals(HttpStatusCode.Forbidden, create(UUID.randomUUID().toString(), "not-an-account").status)
        assertTrue(told().isEmpty())

        val given = UUID.randomUUID().toString()
        assertEquals(HttpStatusCode.Created, create(given, ben.accountId).status)
        assertEquals(1, told().size)
        assertTrue(told().single().contains(ben.accountId) && !told().single().contains("cake"), "who, never what: ${told()}")
        // The offline queue replaying the same create tells nobody again.
        assertEquals(HttpStatusCode.Created, create(given, ben.accountId).status)
        assertEquals(HttpStatusCode.OK, assign(given, Assignments.MEMBER, ben.accountId).status)
        assertEquals(1, told().size)

        // Giving it to yourself, or to nobody, is not news to anybody.
        assertEquals(ana.accountId, assign(given, Assignments.MEMBER, ana.accountId).parse(TaskResponse.serializer()).task.assignee)
        assertEquals(Assignments.UNASSIGNED, assign(given, Assignments.UNASSIGNED, null).parse(TaskResponse.serializer()).task.assignKind)
        assertEquals(1, told().size)
        assertEquals(HttpStatusCode.Forbidden, assign(given, Assignments.MEMBER, cai.accountId).status)
        assertEquals(HttpStatusCode.OK, assign(given, Assignments.MEMBER, ben.accountId).status)
        assertEquals(2, told().size, "given back to Ben is news again")
    }

    @Test
    fun `posting another circle's id back answers nothing about what it is`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val cai = signIn(client, "cai")
        val family = client.family(ana); val others = client.family(cai)
        val taskId = UUID.randomUUID().toString(); val listId = UUID.randomUUID().toString(); val itemId = UUID.randomUUID().toString()
        suspend fun <T> send(grant: SessionGrant, path: String, s: KSerializer<T>, body: T) =
            client.post(path) { auth(grant); contentType(ContentType.Application.Json); setBody(json.encodeToString(s, body)) }
        send(ana, "/v1/circles/$family/tasks", CreateTaskRequest.serializer(), CreateTaskRequest(taskId, "Private to Ana's family"))
        send(ana, "/v1/circles/$family/shopping", CreateShoppingListRequest.serializer(), CreateShoppingListRequest(listId, "Private list"))
        send(ana, "/v1/shopping/$listId/items", CreateShoppingItemRequest.serializer(), CreateShoppingItemRequest(itemId, "Private item"))
        val theirList = UUID.randomUUID().toString()
        send(cai, "/v1/circles/$others/shopping", CreateShoppingListRequest.serializer(), CreateShoppingListRequest(theirList, "Cai's"))

        val answers = listOf(
            send(cai, "/v1/circles/$others/tasks", CreateTaskRequest.serializer(), CreateTaskRequest(taskId, "x")),
            send(cai, "/v1/circles/$others/shopping", CreateShoppingListRequest.serializer(), CreateShoppingListRequest(listId, "x")),
            send(cai, "/v1/shopping/$theirList/items", CreateShoppingItemRequest.serializer(), CreateShoppingItemRequest(itemId, "x"))
        )
        answers.forEach { r ->
            assertEquals(HttpStatusCode.NotFound, r.status)
            assertTrue(!r.bodyAsText().contains("Private"), r.bodyAsText())
        }
    }

    @Test
    fun `a birthday can be taken off by any member, once, and never by a stranger`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben"); val cai = signIn(client, "cai")
        val family = client.family(ana, ben)
        val id = UUID.randomUUID().toString()
        assertEquals(HttpStatusCode.Created, client.post("/v1/circles/$family/birthdays") {
            auth(ana); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(CreateBirthdayRequest.serializer(), CreateBirthdayRequest(id, subjectName = "Gran", month = 4, day = 21)))
        }.status)
        val birthdays = suspend { client.get("/v1/circles/$family/birthdays") { auth(ana) }.parse(BirthdaysResponse.serializer()).birthdays.map { it.birthdayId } }
        assertEquals(listOf(id), birthdays())

        val stranger = client.delete("/v1/birthdays/$id") { auth(cai) }.status
        assertTrue(stranger == HttpStatusCode.Forbidden || stranger == HttpStatusCode.NotFound, "a stranger is refused: $stranger")
        assertEquals(listOf(id), birthdays())

        assertEquals(HttpStatusCode.NoContent, client.delete("/v1/birthdays/$id") { auth(ben) }.status)
        assertEquals(emptyList<String>(), birthdays())
        assertEquals(HttpStatusCode.NoContent, client.delete("/v1/birthdays/$id") { auth(ben) }.status)
    }

    @Test
    fun `an announcement is taken down by its author or the circle's owner, not by any member`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben"); val cai = signIn(client, "cai")
        val family = client.family(ana, ben, cai)
        suspend fun post(author: SessionGrant, body: String): String {
            val id = UUID.randomUUID().toString()
            assertEquals(HttpStatusCode.Created, client.post("/v1/circles/$family/announcements") {
                auth(author); contentType(ContentType.Application.Json)
                setBody(json.encodeToString(CreateAnnouncementRequest.serializer(), CreateAnnouncementRequest(id, body)))
            }.status)
            return id
        }
        val bens = post(ben, "School is closed tomorrow")
        val another = post(ben, "Dinner is at 7")

        // Cai is a member but neither the author nor an owner: refused, and it stays up.
        assertEquals(HttpStatusCode.Forbidden, client.delete("/v1/announcements/$bens") { auth(cai) }.status)
        assertEquals(2, client.announcements(ana, family).announcements.size)
        // The author takes theirs down; the owner may take down anybody's.
        assertEquals(HttpStatusCode.NoContent, client.delete("/v1/announcements/$bens") { auth(ben) }.status)
        assertEquals(HttpStatusCode.NoContent, client.delete("/v1/announcements/$another") { auth(ana) }.status)
        assertTrue(client.announcements(cai, family).announcements.isEmpty())
    }

    @Test
    fun `an announcement is the circle's, and expires without anything having to run`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)

        assertEquals(HttpStatusCode.Created, client.post("/v1/circles/$family/announcements") {
            auth(ana); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(CreateAnnouncementRequest.serializer(), CreateAnnouncementRequest(
                UUID.randomUUID().toString(), "Dinner is at 7", expiresAt = clock.instant().plusSeconds(60)
            )))
        }.status)

        assertEquals(1, client.announcements(ben, family).announcements.size)
        clock.advance(61)
        assertTrue(client.announcements(ben, family).announcements.isEmpty(), "an expired announcement simply stops appearing")
    }

    @Test
    fun `nothing in a planner response carries a route or a position`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val family = client.family(ana)
        val id = UUID.randomUUID().toString()
        client.createGathering(
            ana, family,
            draft(id, venue = VenueDto("The clinic", 31.5204, 74.3587, "12 Example Street", "MapPoint"))
        )

        val from = clock.instant().minusSeconds(60)
        val to = clock.instant().plus(Duration.ofDays(2))
        val body = client.get("/v1/circles/$family/calendar?from=$from&to=$to") { auth(ana) }.bodyAsText()

        // A venue is the address on an invitation and is expected here; a route is not, and never is.
        assertTrue(body.contains("The clinic"), "the venue the host chose is part of the invitation")
        for (forbidden in listOf("polyline", "encodedPolyline", "waypoint", "routeShape", "accuracy", "bearing")) {
            assertFalse(body.contains(forbidden, ignoreCase = true), "a planner response must not carry $forbidden")
        }
    }

    // ---- reminders ------------------------------------------------------------------------------------

    @Test
    fun `only the people who said they are coming are reminded, and only once`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben"); val cy = signIn(client, "cy")
        val family = client.family(ana, ben, cy)
        val id = UUID.randomUUID().toString()
        // Starts in half an hour: inside the one-hour reminder window.
        client.createGathering(ana, family, draft(id, startsIn = 1_800, invite = listOf(ben.accountId, cy.accountId)))
        assertEquals(HttpStatusCode.OK, client.rsvp(ben, id, RsvpStates.GOING).status)
        assertEquals(HttpStatusCode.OK, client.rsvp(cy, id, RsvpStates.DECLINED).status)

        val due = runBlocking { backend.planner.sendDueReminders() }

        assertEquals(1, due.size)
        val recipients = due.single().recipients.map { it.toString() }.toSet()
        assertTrue(recipients.contains(ana.accountId), "the host is reminded")
        assertTrue(recipients.contains(ben.accountId), "somebody going is reminded")
        assertFalse(recipients.contains(cy.accountId), "somebody who declined is not chased about it")

        // The claim is the lock: a second sweep finds nothing, so nobody is reminded twice.
        assertTrue(runBlocking { backend.planner.sendDueReminders() }.isEmpty())
    }

    @Test
    fun `an edit replaces the time and the venue whole, and a moved gathering is reminded again`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val id = UUID.randomUUID().toString()
        client.createGathering(ana, family, draft(id, startsIn = 1_800, venue = VenueDto("The park", 51.5, -0.1, null, "MapPoint")))
        assertEquals(1, backend.planner.sendDueReminders().size)
        suspend fun edit(body: UpdateGatheringRequest) = client.post("/v1/gatherings/$id") {
            auth(ana); contentType(ContentType.Application.Json); setBody(json.encodeToString(UpdateGatheringRequest.serializer(), body))
        }.also { assertEquals(HttpStatusCode.OK, it.status, it.bodyAsText()) }.parse(GatheringResponse.serializer()).gathering

        // A new name alone moves nothing, and reminds nobody twice.
        val renamed = edit(UpdateGatheringRequest(title = "Picnic"))
        assertEquals("The park", renamed.venue?.label)
        assertTrue(renamed.endsAt != null)
        assertTrue(backend.planner.sendDueReminders().isEmpty())

        val later = clock.instant().plusSeconds(3_000)
        val moved = edit(UpdateGatheringRequest(startsAt = later, endsAt = later.plusSeconds(600), zone = "Asia/Karachi", clearVenue = true))
        assertNull(moved.venue)
        assertEquals("Asia/Karachi", moved.zone)
        assertEquals(1, backend.planner.sendDueReminders().size, "the new time has its own reminder")

        val allDay = edit(UpdateGatheringRequest(startsAt = later, allDay = true))
        assertNull(allDay.endsAt)
        assertTrue(allDay.allDay)
    }

    @Test
    fun `nothing far off or already called off is reminded`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val family = client.family(ana)
        val faraway = UUID.randomUUID().toString()
        val cancelled = UUID.randomUUID().toString()
        client.createGathering(ana, family, draft(faraway, startsIn = 86_400))
        client.createGathering(ana, family, draft(cancelled, startsIn = 1_800))
        assertEquals(HttpStatusCode.OK, client.delete("/v1/gatherings/$cancelled") { auth(ana) }.status)

        assertTrue(runBlocking { backend.planner.sendDueReminders() }.isEmpty())
    }

    // ---- helpers ------------------------------------------------------------------------------------

    private suspend fun HttpClient.rsvp(grant: SessionGrant, gathering: String, answer: String, shareArrival: Boolean = false): HttpResponse =
        post("/v1/gatherings/$gathering/rsvp") {
            auth(grant); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(RespondToGatheringRequest.serializer(), RespondToGatheringRequest(answer, shareArrival)))
        }

    private suspend fun HttpClient.tasks(grant: SessionGrant, circle: String): TasksResponse {
        val r = get("/v1/circles/$circle/tasks") { auth(grant) }
        assertEquals(HttpStatusCode.OK, r.status, r.bodyAsText())
        return r.parse(TasksResponse.serializer())
    }

    private suspend fun HttpClient.announcements(grant: SessionGrant, circle: String): AnnouncementsResponse {
        val r = get("/v1/circles/$circle/announcements") { auth(grant) }
        assertEquals(HttpStatusCode.OK, r.status, r.bodyAsText())
        return r.parse(AnnouncementsResponse.serializer())
    }

    private suspend fun HttpClient.tick(grant: SessionGrant, itemId: String, completed: Boolean): ShoppingItemDto {
        val r = post("/v1/shopping-items/$itemId") {
            auth(grant); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(UpdateShoppingItemRequest.serializer(), UpdateShoppingItemRequest(completed = completed)))
        }
        assertEquals(HttpStatusCode.OK, r.status, r.bodyAsText())
        return r.parse(ShoppingItemDto.serializer())
    }

    // ---- event to place to navigation, and arrival (docs/adr/0044) ---------------------------------

    private val hall = VenueDto("Gulberg community hall", 31.5204, 74.3587, "12 Main Boulevard", "SavedPlace")

    private suspend fun HttpClient.startTrip(
        grant: SessionGrant, tripId: String, gathering: String?, label: String = "Gulberg community hall"
    ): HttpResponse = post("/v1/trips") {
        auth(grant); contentType(ContentType.Application.Json)
        setBody(json.encodeToString(StartTripRequest.serializer(), StartTripRequest(
            tripId = tripId, destinationLabel = label, startedAt = clock.instant(), gatheringId = gathering
        )))
    }

    private suspend fun HttpClient.progress(
        grant: SessionGrant, tripId: String, state: String,
        etaAt: Instant? = clock.instant().plusSeconds(900),
        computedAt: Instant? = clock.instant()
    ): HttpResponse = post("/v1/trips/$tripId/progress") {
        auth(grant); contentType(ContentType.Application.Json)
        setBody(json.encodeToString(UpdateTripRequest.serializer(), UpdateTripRequest(
            state = state, updatedAt = clock.instant(), etaAt = etaAt,
            etaSource = if (etaAt == null) null else TripEtaSources.LIVE_ROUTE,
            etaComputedAt = computedAt, remainingSeconds = 600, progressFraction = 0.4f
        )))
    }

    private suspend fun HttpClient.arrivalOf(grant: SessionGrant, gathering: String, who: String) =
        get("/v1/gatherings/$gathering/attendees") { auth(grant) }
            .parse(AttendeesResponse.serializer()).attendees.single { it.accountId == who }

    /** Ben is invited, says yes, agrees to be seen on the way, and sets off. */
    private suspend fun HttpClient.benIsOnHisWay(ben: SessionGrant, gathering: String): String {
        assertEquals(HttpStatusCode.OK, rsvp(ben, gathering, RsvpStates.GOING, shareArrival = true).status)
        val tripId = UUID.randomUUID().toString()
        assertEquals(HttpStatusCode.Created, startTrip(ben, tripId, gathering).status)
        assertEquals(HttpStatusCode.OK, progress(ben, tripId, "Active").status)
        return tripId
    }

    @Test
    fun `somebody on their way to a gathering is shown as on their way, with when they expect to arrive`() =
        TestInfra.app(backend) {
            val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
            val family = client.family(ana, ben)
            val id = UUID.randomUUID().toString()
            client.createGathering(ana, family, draft(id, invite = listOf(ben.accountId), venue = hall))

            client.benIsOnHisWay(ben, id)

            val line = client.arrivalOf(ana, id, ben.accountId)
            assertEquals("EnRoute", line.arrival, "the host can see him coming, because he said she could")
            assertNotNull(line.etaAt, "and an ETA, which is the whole point of telling her")
        }

    @Test
    fun `a journey that is not to the gathering says nothing about the gathering`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val id = UUID.randomUUID().toString()
        client.createGathering(ana, family, draft(id, invite = listOf(ben.accountId), venue = hall))
        assertEquals(HttpStatusCode.OK, client.rsvp(ben, id, RsvpStates.GOING, shareArrival = true).status)

        // The same venue by name, but no gathering was declared: Cirava does not match journeys
        // to events by where they happen to end.
        val tripId = UUID.randomUUID().toString()
        assertEquals(HttpStatusCode.Created, client.startTrip(ben, tripId, gathering = null).status)
        assertEquals(HttpStatusCode.OK, client.progress(ben, tripId, "Active").status)

        assertEquals("NotStarted", client.arrivalOf(ana, id, ben.accountId).arrival)
    }

    @Test
    fun `a trip cannot claim to be to a gathering its traveller is no part of`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben"); val cara = signIn(client, "cara")
        val family = client.family(ana, ben, cara)
        val id = UUID.randomUUID().toString()
        // Ben is invited; Cara can see it because the circle can, but it is not hers to join.
        client.createGathering(ana, family, draft(id, invite = listOf(ben.accountId), venue = hall))

        val attempt = client.startTrip(cara, UUID.randomUUID().toString(), gathering = id)
        assertEquals(HttpStatusCode.Forbidden, attempt.status, attempt.bodyAsText())

        // And a gathering that does not exist is refused the same way, so this call cannot be
        // used to find out whether one does.
        assertEquals(
            HttpStatusCode.Forbidden,
            client.startTrip(ben, UUID.randomUUID().toString(), gathering = UUID.randomUUID().toString()).status
        )
    }

    @Test
    fun `an ETA nobody has refreshed is a gap in knowledge, not a prediction`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val id = UUID.randomUUID().toString()
        client.createGathering(ana, family, draft(id, startsIn = 14_400, invite = listOf(ben.accountId), venue = hall))
        val tripId = client.benIsOnHisWay(ben, id)

        // His phone comes back after half an hour with the arrival time it worked out before it
        // went quiet. The trip is still live, and the honest answer is that there is no recent
        // update — not a time he stopped heading for thirty minutes ago.
        val old = clock.instant().minusSeconds(31 * 60)
        assertEquals(
            HttpStatusCode.OK,
            client.progress(ben, tripId, "Active", etaAt = old.plusSeconds(900), computedAt = old).status
        )

        val line = client.arrivalOf(ana, id, ben.accountId)
        assertEquals("Unavailable", line.arrival)
        assertNull(line.etaAt, "a stale arrival time is not shown at all")
    }

    @Test
    fun `arriving is arriving, and giving up is not`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val arrive = UUID.randomUUID().toString()
        client.createGathering(ana, family, draft(arrive, invite = listOf(ben.accountId), venue = hall))
        val tripId = client.benIsOnHisWay(ben, arrive)

        assertEquals(HttpStatusCode.OK, client.progress(ben, tripId, "Completed", etaAt = null, computedAt = null).status)
        assertEquals("Arrived", client.arrivalOf(ana, arrive, ben.accountId).arrival)

        // A journey he gave up on is not an arrival and not a refusal to share: he has simply not
        // set off in any way Cirava can stand behind, and it says that rather than guessing why.
        val gaveUp = UUID.randomUUID().toString()
        client.createGathering(ana, family, draft(gaveUp, invite = listOf(ben.accountId), venue = hall))
        val second = client.benIsOnHisWay(ben, gaveUp)
        assertEquals(HttpStatusCode.OK, client.progress(ben, second, "Cancelled", etaAt = null, computedAt = null).status)
        assertEquals("NotStarted", client.arrivalOf(ana, gaveUp, ben.accountId).arrival)
    }

    @Test
    fun `your own line tells you the truth about your own journey`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val id = UUID.randomUUID().toString()
        client.createGathering(ana, family, draft(id, invite = listOf(ben.accountId), venue = hall))
        client.benIsOnHisWay(ben, id)

        // Reading "not sharing" on his own line while sharing would teach him that the whole
        // screen is guesswork.
        assertEquals("EnRoute", client.arrivalOf(ben, id, ben.accountId).arrival)
    }

    @Test
    fun `the sharing switch is told what the person actually chose`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val id = UUID.randomUUID().toString()
        client.createGathering(ana, family, draft(id, invite = listOf(ben.accountId), venue = hall))

        suspend fun sharingAsSeenBy(grant: SessionGrant): Boolean =
            client.get("/v1/gatherings/$id") { auth(grant) }
                .parse(GatheringResponse.serializer()).gathering.sharingArrival

        assertFalse(sharingAsSeenBy(ben), "nothing is shared until somebody says so")
        client.rsvp(ben, id, RsvpStates.GOING, shareArrival = true)
        assertTrue(sharingAsSeenBy(ben))
        assertFalse(sharingAsSeenBy(ana), "and it is his answer, not everybody's")

        client.rsvp(ben, id, RsvpStates.GOING, shareArrival = false)
        assertFalse(sharingAsSeenBy(ben), "turning it off turns it off")
        assertEquals("NotSharing", client.arrivalOf(ana, id, ben.accountId).arrival)
    }
}
