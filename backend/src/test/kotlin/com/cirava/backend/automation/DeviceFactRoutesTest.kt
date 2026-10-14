package com.cirava.backend.automation

import com.cirava.contract.v1.AutomationExecutionsResponse
import com.cirava.contract.v1.AutomationOutcomes

import com.cirava.backend.Backend
import com.cirava.backend.notifications.LocalSinkEmailProvider
import com.cirava.backend.testing.IdentityClient
import com.cirava.backend.testing.IdentityClient.auth
import com.cirava.backend.testing.IdentityClient.errorReason
import com.cirava.backend.testing.IdentityClient.parse
import com.cirava.backend.testing.MutableClock
import com.cirava.backend.testing.TestInfra
import com.cirava.contract.v1.ActionDto
import com.cirava.contract.v1.ConditionDto
import com.cirava.contract.v1.CreateAutomationRequest
import com.cirava.contract.v1.CreateInvitationRequest
import com.cirava.contract.v1.CreateInvitationResponse
import com.cirava.contract.v1.DeviceFactKinds
import com.cirava.contract.v1.FactReasons
import com.cirava.contract.v1.InvitationTokenRequest
import com.cirava.contract.v1.PublishFactRequest
import com.cirava.contract.v1.PublishFactResponse
import com.cirava.contract.v1.SessionGrant
import com.cirava.contract.v1.TriggerDto
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/**
 * `POST /v1/facts` — the endpoint that lets the five device-observed triggers fire at all.
 *
 * The cases that matter here are the refusals. An ingest that accepted everything would make the
 * triggers work and open a forgery surface at the same time, and "the happy path works" would not
 * have noticed.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DeviceFactRoutesTest {
    private val clock = MutableClock()
    private val sink = LocalSinkEmailProvider()

    private val backend: Backend = TestInfra.backend(clock, email = sink)
    private val json = IdentityClient.json

    @BeforeEach
    fun clean() {
        runBlocking { TestInfra.clear(backend.db) }
        sink.clear()
    }

    /**
     * What a rule's history says it did, read through the API.
     *
     * Deliberately not an `AutomationActions` double. The routes use the backend's own service with
     * its real actions, so a recording double would stay empty for every route-driven test and the
     * assertions would pass vacuously. The execution record is also the authoritative answer — it is
     * a persisted row with the outcome in it, which is what the revocation gate reads.
     */
    private suspend fun HttpClient.outcomes(grant: SessionGrant, ruleId: String): List<String> =
        get("/v1/automations/$ruleId/executions") { auth(grant) }
            .parse(AutomationExecutionsResponse.serializer()).executions.map { it.outcome }

    @AfterAll
    fun close() = backend.close()

    private suspend fun signIn(client: HttpClient, name: String) =
        IdentityClient.signIn(client, sink, "$name@example.com", IdentityClient.device("device-fact-$name-1", name)).session

    private suspend fun HttpClient.publish(
        grant: SessionGrant,
        kind: String = DeviceFactKinds.DRIVING_STARTED,
        factId: String = UUID.randomUUID().toString(),
        reference: String? = null
    ): HttpResponse = post("/v1/facts") {
        auth(grant); contentType(ContentType.Application.Json)
        setBody(json.encodeToString(PublishFactRequest.serializer(), PublishFactRequest(factId, kind, clock.instant(), reference)))
    }

    private suspend fun HttpClient.rule(
        grant: SessionGrant,
        circleId: String? = null,
        subjectId: String? = null,
        trigger: TriggerDto = TriggerDto.StartsDriving
    ): String {
        val id = UUID.randomUUID().toString()
        post("/v1/automations") {
            auth(grant); contentType(ContentType.Application.Json)
            setBody(
                json.encodeToString(
                    CreateAutomationRequest.serializer(),
                    CreateAutomationRequest(id, circleId, subjectId, trigger, emptyList<ConditionDto>(), ActionDto.RemindMe, 0)
                )
            )
        }
        return id
    }

    private suspend fun HttpClient.family(owner: SessionGrant, other: SessionGrant): String {
        val created = post("/v1/circles") {
            auth(owner); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(com.cirava.contract.v1.CreateCircleRequest.serializer(), com.cirava.contract.v1.CreateCircleRequest("Family", "Permanent")))
            headers.append("Idempotency-Key", UUID.randomUUID().toString())
        }
        val circle = Regex("\"circleId\":\"([^\"]+)\"").find(created.bodyAsText())!!.groupValues[1]
        val inv = post("/v1/circles/$circle/invitations") {
            auth(owner); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(CreateInvitationRequest.serializer(), CreateInvitationRequest(other.accountId)))
            headers.append("Idempotency-Key", UUID.randomUUID().toString())
        }.parse(CreateInvitationResponse.serializer())
        post("/v1/invitations/accept") {
            auth(other); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(InvitationTokenRequest.serializer(), InvitationTokenRequest(inv.token)))
            headers.append("Idempotency-Key", UUID.randomUUID().toString())
        }
        return circle
    }

    // ---- the forgery surface, which is the reason the allowlist is exclusive ----------------------

    @Test
    fun `a device cannot publish a fact the server produces`() = TestInfra.app(backend) {
        val me = signIn(client, "me")
        // These three are derived by the server from state it already holds. A device that could post
        // them could make somebody else's rule believe a trip ended or a gathering started -- and
        // "tell me when she arrives" is exactly the rule somebody would want to forge.
        for (kind in listOf("TripArrived", "TripCompleted", "GatheringBegan", "TimeReached", "TripStarted")) {
            val r = client.publish(me, kind = kind)
            assertEquals(HttpStatusCode.Forbidden, r.status, "$kind should not be publishable: ${r.bodyAsText()}")
            assertEquals(FactReasons.KIND_NOT_PUBLISHABLE, r.errorReason())
        }
    }

    @Test
    fun `a kind that is not a fact kind at all is refused rather than decoded`() = TestInfra.app(backend) {
        val me = signIn(client, "me")
        val r = client.publish(me, kind = "WhenTheMoonIsFull")
        assertEquals(HttpStatusCode.Forbidden, r.status)
        assertEquals(FactReasons.KIND_NOT_PUBLISHABLE, r.errorReason())
    }

    @Test
    fun `a place fact without its place, and an activity fact with one, are both refused`() = TestInfra.app(backend) {
        val me = signIn(client, "me")
        // A place fact with no reference would match every place rule the subject owns.
        val noPlace = client.publish(me, kind = DeviceFactKinds.PLACE_ENTERED, reference = null)
        assertEquals(HttpStatusCode.BadRequest, noPlace.status, noPlace.bodyAsText())
        assertEquals(FactReasons.MALFORMED, noPlace.errorReason())

        // And an activity fact carrying one is a device sending something nobody asked it for.
        val extra = client.publish(me, kind = DeviceFactKinds.DRIVING_STARTED, reference = UUID.randomUUID().toString())
        assertEquals(HttpStatusCode.BadRequest, extra.status, extra.bodyAsText())
        assertEquals(FactReasons.MALFORMED, extra.errorReason())
    }

    @Test
    fun `an unauthenticated publish is refused`() = TestInfra.app(backend) {
        val r = client.post("/v1/facts") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(PublishFactRequest.serializer(), PublishFactRequest(UUID.randomUUID().toString(), DeviceFactKinds.DRIVING_STARTED, clock.instant(), null)))
        }
        assertEquals(HttpStatusCode.Unauthorized, r.status)
    }

    // ---- that it actually works, which is the point of the whole gap ------------------------------

    @Test
    fun `a published fact runs the subject's own rule`() = TestInfra.app(backend) {
        val me = signIn(client, "me")
        val rule = client.rule(me)
        val r = client.publish(me)
        assertEquals(HttpStatusCode.OK, r.status, r.bodyAsText())
        assertEquals(1, r.parse(PublishFactResponse.serializer()).executed)
        assertEquals(listOf(AutomationOutcomes.EXECUTED), client.outcomes(me, rule), "the rule's own history says it ran")
    }

    @Test
    fun `a published fact reaches a circle rule without the device naming the circle`() = TestInfra.app(backend) {
        val watcher = signIn(client, "watcher")
        val subject = signIn(client, "subject")
        val circle = client.family(watcher, subject)
        // The watcher's rule about the subject, in the circle. The subject's phone sends no circle id
        // at all -- the server expands over the subject's Active memberships, which is the only side
        // that knows them.
        val rule = client.rule(watcher, circleId = circle, subjectId = subject.accountId)

        val r = client.publish(subject)
        assertEquals(HttpStatusCode.OK, r.status, r.bodyAsText())
        assertEquals(listOf(AutomationOutcomes.EXECUTED), client.outcomes(watcher, rule), "the circle rule fired")
    }

    @Test
    fun `the same fact twice runs a rule once`() = TestInfra.app(backend) {
        val me = signIn(client, "me")
        val rule = client.rule(me)
        val factId = UUID.randomUUID().toString()
        val first = client.publish(me, factId = factId)
        val again = client.publish(me, factId = factId)
        assertEquals(HttpStatusCode.OK, first.status)
        assertEquals(HttpStatusCode.OK, again.status, "a retry is answered, not refused")
        // The execution primary key is (automation_id, version, fact_id); a retried POST is the same
        // observation and must not notify anybody a second time.
        assertEquals(listOf(AutomationOutcomes.EXECUTED), client.outcomes(me, rule), "one record for one observation")
    }

    @Test
    fun `a fact from someone who only shares an unaccepted invitation runs nothing`() = TestInfra.app(backend) {
        val watcher = signIn(client, "watcher")
        val subject = signIn(client, "subject")
        // Invited, never accepted: the circle exists and the membership is not Active.
        val created = client.post("/v1/circles") {
            auth(watcher); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(com.cirava.contract.v1.CreateCircleRequest.serializer(), com.cirava.contract.v1.CreateCircleRequest("Family", "Permanent")))
            headers.append("Idempotency-Key", UUID.randomUUID().toString())
        }
        val circle = Regex("\"circleId\":\"([^\"]+)\"").find(created.bodyAsText())!!.groupValues[1]
        client.post("/v1/circles/$circle/invitations") {
            auth(watcher); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(CreateInvitationRequest.serializer(), CreateInvitationRequest(subject.accountId)))
            headers.append("Idempotency-Key", UUID.randomUUID().toString())
        }
        val rule = client.rule(watcher, circleId = circle, subjectId = subject.accountId)

        client.publish(subject)
        // An invitation is not consent. A rule in a circle somebody has been asked to join must not
        // fire on their movements before they join it.
        assertEquals(emptyList<String>(), client.outcomes(watcher, rule), "nothing fired on a circle nobody joined")
    }
}
