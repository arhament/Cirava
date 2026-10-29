package com.cirava.backend.assistant

import com.cirava.backend.Backend
import com.cirava.backend.notifications.LocalSinkEmailProvider
import com.cirava.backend.testing.IdentityClient
import com.cirava.backend.testing.IdentityClient.auth
import com.cirava.backend.testing.IdentityClient.parse
import com.cirava.backend.testing.MutableClock
import com.cirava.backend.testing.TestInfra
import com.cirava.contract.v1.AskAssistantRequest
import com.cirava.contract.v1.AskAssistantResponse
import com.cirava.contract.v1.AssistantCardDto
import com.cirava.contract.v1.AssistantLimits
import com.cirava.contract.v1.AssistantMessageDto
import com.cirava.contract.v1.AssistantOutcomes
import com.cirava.contract.v1.AssistantReasons
import com.cirava.contract.v1.AssistantRoles
import com.cirava.contract.v1.AssistantStatusResponse
import com.cirava.contract.v1.CircleMutationResponse
import com.cirava.contract.v1.CreateCircleRequest
import com.cirava.contract.v1.CreateInvitationRequest
import com.cirava.contract.v1.CreateInvitationResponse
import com.cirava.contract.v1.CreateLocationGrantRequest
import com.cirava.contract.v1.InvitationTokenRequest
import com.cirava.contract.v1.LocationPointDto
import com.cirava.contract.v1.PublishLocationRequest
import com.cirava.contract.v1.SessionGrant
import com.cirava.contract.v1.TaskResponse
import com.cirava.contract.v1.TasksResponse
import io.ktor.client.HttpClient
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
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/**
 * The assistant end to end over real services, with a scripted model (docs/adr/0049).
 *
 * The model here is a script, which is the point: what is under test is everything around the model —
 * that a tool reads only what the asker may see, that coordinates reach the asker's cards and not the
 * provider, that a stranger's question never reaches the provider at all, that nothing is written
 * until the person confirms it, that the loop ends, and that the audit holds identifiers only.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AssistantFlowTest {

    /** A model that does what the test says and remembers every request it was sent. */
    class ScriptedModel : AssistantModel {
        override val id = "scripted-model"
        val requests = ArrayList<ModelRequest>()
        var script: (round: Int) -> ModelReply = { ModelReply.Final("Fine.") }
        override suspend fun reply(request: ModelRequest): ModelReply {
            requests += request.copy(turns = request.turns.toList())
            return script(requests.size - 1)
        }
    }

    private val sink = LocalSinkEmailProvider()
    private val clock = MutableClock()
    private val model = ScriptedModel()
    private val backend: Backend = TestInfra.backend(clock, email = sink, assistantModel = model)
    private val bare: Backend = TestInfra.backend(clock, email = sink)
    private val json = IdentityClient.json

    @BeforeEach
    fun clean() {
        runBlocking { TestInfra.clear(backend.db) }; TestInfra.clearRedis(); sink.clear()
        model.requests.clear(); model.script = { ModelReply.Final("Fine.") }
    }

    @AfterAll
    fun close() { backend.close(); bare.close() }

    private fun call(vararg calls: Pair<String, JsonObject>) =
        ModelReply.UseTools("", calls.mapIndexed { i, (name, input) -> ToolCall("call-$i", name, input) }, "scripted-state")

    private suspend fun signIn(client: HttpClient, name: String) =
        IdentityClient.signIn(client, sink, "$name@example.com", IdentityClient.device("device-ai-$name-1", name)).session

    private suspend fun <T> HttpClient.mutate(path: String, grant: SessionGrant, serializer: KSerializer<T>, body: T): HttpResponse =
        post(path) { auth(grant); header("Idempotency-Key", UUID.randomUUID().toString()); contentType(ContentType.Application.Json); setBody(json.encodeToString(serializer, body)) }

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

    private suspend fun HttpClient.share(granter: SessionGrant, circle: String, recipient: SessionGrant) {
        val r = post("/v1/circles/$circle/location-grants") {
            auth(granter); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(CreateLocationGrantRequest.serializer(), CreateLocationGrantRequest(recipient.accountId, null)))
        }
        assertTrue(r.status.value in 200..299, r.bodyAsText())
    }

    private suspend fun HttpClient.publish(grant: SessionGrant, lat: Double, lon: Double) {
        val point = LocationPointDto(1, lat, lon, clock.instant().minusSeconds(240), 12f, "Gnss", "Precise", false)
        val r = post("/v1/location/publish") { auth(grant); contentType(ContentType.Application.Json); setBody(json.encodeToString(PublishLocationRequest.serializer(), PublishLocationRequest(listOf(point)))) }
        assertEquals(HttpStatusCode.OK, r.status, r.bodyAsText())
    }

    private suspend fun HttpClient.ask(grant: SessionGrant, circle: String, question: String, labels: Map<String, String> = emptyMap(), history: List<AssistantMessageDto> = emptyList()): HttpResponse =
        post("/v1/assistant/ask") {
            auth(grant); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(AskAssistantRequest.serializer(), AskAssistantRequest(circle, history + AssistantMessageDto(AssistantRoles.PERSON, question), labels, "Asia/Karachi")))
        }

    private suspend fun auditRows(): List<List<String>> = backend.db.read { tx ->
        tx.query("SELECT account_id, circle_id, tool, outcome FROM assistant_tool_calls ORDER BY id") { rs ->
            listOf(rs.getString("account_id"), rs.getString("circle_id"), rs.getString("tool"), rs.getString("outcome"))
        }
    }

    /** Every tool result the model was sent, as the text it read. */
    private fun toolTexts(): List<String> = model.requests.flatMap { r -> r.turns.filterIsInstance<ModelTurn.Results>().flatMap { t -> t.outputs.map { it.content } } }

    // ---- availability --------------------------------------------------------------------------------

    @Test
    fun `without a provider the assistant says it is not set up, and nothing is asked of anyone`() = TestInfra.app(bare) {
        val ana = signIn(client, "ana")
        val circle = client.family(ana)
        val status = client.get("/v1/assistant/status") { auth(ana) }.parse(AssistantStatusResponse.serializer())
        assertFalse(status.available)
        val r = client.ask(ana, circle, "Where is everyone?")
        assertEquals(HttpStatusCode.ServiceUnavailable, r.status)
        assertTrue(r.bodyAsText().contains(AssistantReasons.NOT_CONFIGURED))
    }

    // ---- reading as the person asking ----------------------------------------------------------------

    @Test
    fun `locations are read as the asker, and coordinates reach the cards but never the model`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben"); val cy = signIn(client, "cy")
        val circle = client.family(ana, ben, cy)
        client.share(ben, circle, ana)          // Ben lets Ana see him
        client.share(cy, circle, ben)           // Cy lets only Ben see her
        client.publish(ben, 31.5204, 74.3587)
        client.publish(cy, 24.8607, 67.0011)
        model.script = { round -> if (round == 0) call("member_locations" to JsonObject(emptyMap())) else ModelReply.Final("Ben was updated 4 minutes ago [c1].") }

        val r = client.ask(ana, circle, "Where is Ben?", labels = mapOf(ben.accountId to "Ben"))
        assertEquals(HttpStatusCode.OK, r.status, r.bodyAsText())
        val answer = r.parse(AskAssistantResponse.serializer())
        assertEquals(AssistantOutcomes.ANSWERED, answer.outcome)
        assertTrue(answer.grounded)
        assertEquals("scripted-model", answer.model)

        val benCard = answer.cards.filterIsInstance<AssistantCardDto.MemberLocation>().single()
        assertEquals(ben.accountId, benCard.accountId)
        assertEquals(31.5204, benCard.latitude, 1e-9)
        assertEquals(74.3587, benCard.longitude, 1e-9)
        val cyCard = answer.cards.filterIsInstance<AssistantCardDto.MemberUnavailable>().single()
        assertEquals(cy.accountId, cyCard.accountId)
        assertEquals("NotShared", cyCard.reason)

        val sent = toolTexts().single()
        for (leak in listOf("31.52", "74.35", "24.86", "67.00", "latitude", "longitude", "accuracy", ben.accountId, cy.accountId, ana.accountId)) {
            assertFalse(sent.contains(leak), "the model was sent '$leak': $sent")
        }
        assertTrue(sent.contains("\"label\":\"Ben\""), sent)
        assertTrue(sent.contains("\"updatedMinutesAgo\":4"), sent)
        assertTrue(sent.contains("NotShared"), sent)

        assertEquals(listOf(listOf(ana.accountId, circle, "member_locations", "ok")), auditRows())
    }

    @Test
    fun `the audit is identifiers and outcomes, with no column for content`() = TestInfra.app(backend) {
        val columns = backend.db.read { tx ->
            tx.query("SELECT column_name FROM information_schema.columns WHERE table_name = 'assistant_tool_calls' ORDER BY column_name") { it.getString(1) }
        }
        assertEquals(listOf("account_id", "called_at", "circle_id", "id", "outcome", "tool"), columns)
    }

    @Test
    fun `a stranger's question never reaches the model`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val dee = signIn(client, "dee")
        val circle = client.family(ana)
        val r = client.ask(dee, circle, "Where is everyone in this circle?")
        assertEquals(HttpStatusCode.NotFound, r.status)
        assertTrue(model.requests.isEmpty())
        assertTrue(auditRows().isEmpty())
    }

    @Test
    fun `a tool the assistant does not have is refused and recorded as such`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val circle = client.family(ana)
        model.script = { round -> if (round == 0) call("read_messages" to JsonObject(emptyMap())) else ModelReply.Final("I can't read messages.") }
        val answer = client.ask(ana, circle, "What did Ben text me?").parse(AskAssistantResponse.serializer())
        assertFalse(answer.grounded, "a refused call grounds nothing")
        assertTrue(toolTexts().single().contains("error"))
        assertEquals(listOf(listOf(ana.accountId, circle, "unknown", "invalid")), auditRows())
    }

    @Test
    fun `an answer with no tool call is marked as not checked`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val circle = client.family(ana)
        model.script = { ModelReply.Final("Hello.") }
        val answer = client.ask(ana, circle, "Hi").parse(AskAssistantResponse.serializer())
        assertFalse(answer.grounded)
        assertTrue(answer.cards.isEmpty())
    }

    // ---- writes are proposals ------------------------------------------------------------------------

    @Test
    fun `a proposed task exists only once its own asker confirms it, and only once`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val circle = client.family(ana, ben)
        model.script = { round ->
            if (round == 0) call("propose_task" to buildJsonObject { put("title", "Buy milk"); put("due", JsonNull); put("notes", JsonNull) })
            else ModelReply.Final("I've suggested it [c1]; tap Confirm to add it.")
        }
        val answer = client.ask(ana, circle, "Remind us to buy milk").parse(AskAssistantResponse.serializer())
        val proposal = answer.cards.filterIsInstance<AssistantCardDto.ProposedTask>().single()
        assertEquals("Buy milk", proposal.title)

        suspend fun tasks() = client.get("/v1/circles/$circle/tasks") { auth(ana) }.parse(TasksResponse.serializer()).tasks
        assertTrue(tasks().isEmpty(), "nothing exists before confirmation")

        suspend fun confirm(grant: SessionGrant) = client.post("/v1/assistant/proposals/${proposal.proposalId}/confirm") { auth(grant) }
        assertEquals(HttpStatusCode.NotFound, confirm(ben).status, "somebody else cannot confirm it")
        val created = confirm(ana)
        assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
        assertEquals("Buy milk", created.parse(TaskResponse.serializer()).task.title)
        assertEquals(listOf("Buy milk"), tasks().map { it.title })
        assertEquals(HttpStatusCode.NotFound, confirm(ana).status, "a proposal is used once")
    }

    @Test
    fun `an expired proposal cannot be confirmed`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val circle = client.family(ana)
        model.script = { round ->
            if (round == 0) call("propose_task" to buildJsonObject { put("title", "Call grandma"); put("due", JsonNull); put("notes", JsonNull) })
            else ModelReply.Final("Suggested [c1].")
        }
        val proposal = client.ask(ana, circle, "Remind me to call grandma").parse(AskAssistantResponse.serializer())
            .cards.filterIsInstance<AssistantCardDto.ProposedTask>().single()
        clock.advance(11 * 60)
        val fresh = signIn(client, "ana")   // the access token aged with the clock
        assertEquals(HttpStatusCode.NotFound, client.post("/v1/assistant/proposals/${proposal.proposalId}/confirm") { auth(fresh) }.status)
    }

    @Test
    fun `a proposal with a due time in the past is sent back to the model, not stored`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val circle = client.family(ana)
        model.script = { round ->
            if (round == 0) call("propose_task" to buildJsonObject { put("title", "Old"); put("due", JsonPrimitive("2001-01-01T10:00+05:00")); put("notes", JsonNull) })
            else ModelReply.Final("That time has passed.")
        }
        val answer = client.ask(ana, circle, "Remind me yesterday").parse(AskAssistantResponse.serializer())
        assertTrue(answer.cards.isEmpty())
        assertEquals(listOf(listOf(ana.accountId, circle, "propose_task", "invalid")), auditRows())
    }

    // ---- bounds ----------------------------------------------------------------------------------------

    @Test
    fun `the loop ends after a bounded number of rounds and says it did not finish`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val circle = client.family(ana)
        model.script = { call("circle_members" to JsonObject(emptyMap())) }
        val answer = client.ask(ana, circle, "Keep checking").parse(AskAssistantResponse.serializer())
        assertEquals(AssistantOutcomes.INCOMPLETE, answer.outcome)
        assertEquals(AssistantService.ROUNDS_EXHAUSTED, answer.text)
        assertEquals(AssistantLimits.MAX_TOOL_ROUNDS, model.requests.size)
        assertEquals(AssistantLimits.MAX_TOOL_ROUNDS, auditRows().size)
        assertTrue(answer.cards.isEmpty(), "circle_members produces no card")
    }

    @Test
    fun `history must alternate and end with the person, within the limits`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val circle = client.family(ana)
        suspend fun raw(body: AskAssistantRequest) = client.post("/v1/assistant/ask") {
            auth(ana); contentType(ContentType.Application.Json); setBody(json.encodeToString(AskAssistantRequest.serializer(), body))
        }.status
        val q = AssistantMessageDto(AssistantRoles.PERSON, "Hi")
        val a = AssistantMessageDto(AssistantRoles.ASSISTANT, "Hello")
        assertEquals(HttpStatusCode.BadRequest, raw(AskAssistantRequest(circle, listOf(a, q))))
        assertEquals(HttpStatusCode.BadRequest, raw(AskAssistantRequest(circle, listOf(q, a))))
        assertEquals(HttpStatusCode.BadRequest, raw(AskAssistantRequest(circle, listOf(AssistantMessageDto(AssistantRoles.PERSON, "x".repeat(AssistantLimits.MAX_MESSAGE_CHARS + 1))))))
        assertEquals(HttpStatusCode.BadRequest, raw(AskAssistantRequest(circle, List(AssistantLimits.MAX_MESSAGES + 1) { if (it % 2 == 0) q else a })))
        assertEquals(HttpStatusCode.BadRequest, raw(AskAssistantRequest(circle, listOf(q), timeZone = "Mars/Olympus")))
        assertEquals(HttpStatusCode.BadRequest, raw(AskAssistantRequest(circle, listOf(q), labels = mapOf("not-an-id" to "Ben"))))
        assertTrue(model.requests.isEmpty())
        assertEquals(HttpStatusCode.OK, raw(AskAssistantRequest(circle, listOf(q, a, q))))
        val sent = model.requests.single().turns
        assertEquals(listOf(ModelTurn.Person("Hi"), ModelTurn.Assistant("Hello"), ModelTurn.Person("Hi")), sent)
    }

    @Test
    fun `asking is limited per account per hour`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val circle = client.family(ana)
        repeat(AssistantLimits.ASKS_PER_HOUR.toInt()) { assertEquals(HttpStatusCode.OK, client.ask(ana, circle, "Hi").status) }
        assertEquals(HttpStatusCode.TooManyRequests, client.ask(ana, circle, "Hi").status)
    }

    @Test
    fun `a provider failure is a failure, not an answer`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val circle = client.family(ana)
        model.script = { throw AssistantProviderException("OverloadedException: 529") }
        val r = client.ask(ana, circle, "Where is everyone?")
        assertEquals(HttpStatusCode.ServiceUnavailable, r.status)
        assertTrue(r.bodyAsText().contains(AssistantReasons.PROVIDER_FAILED))
    }

    @Test
    fun `a refusal is reported as a refusal`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val circle = client.family(ana)
        model.script = { ModelReply.Refused("") }
        val answer = client.ask(ana, circle, "Something it declines").parse(AskAssistantResponse.serializer())
        assertEquals(AssistantOutcomes.REFUSED, answer.outcome)
    }

    @Test
    fun `the prompt and the tool list are the same for every question`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val one = client.family(ana); val two = client.family(ben)
        client.ask(ana, one, "First"); client.ask(ben, two, "Second")
        val (a, b) = model.requests
        assertEquals(a.system, b.system)
        assertEquals(a.tools, b.tools)
        assertEquals(
            listOf("circle_members", "member_locations", "shared_trips", "safety_status", "upcoming_events", "open_tasks", "propose_task"),
            a.tools.map { it.name }
        )
        for (t in a.tools) assertEquals(JsonPrimitive(false), t.inputSchema["additionalProperties"], t.name)
    }
}
