package com.cirava.backend.driving

import com.cirava.backend.Backend
import com.cirava.backend.notifications.LocalSinkEmailProvider
import com.cirava.backend.testing.IdentityClient
import com.cirava.backend.testing.IdentityClient.auth
import com.cirava.backend.testing.IdentityClient.parse
import com.cirava.backend.testing.MutableClock
import com.cirava.backend.testing.TestInfra
import com.cirava.contract.v1.CircleDrivingResponse
import com.cirava.contract.v1.CircleMutationResponse
import com.cirava.contract.v1.CreateCircleRequest
import com.cirava.contract.v1.CreateInvitationRequest
import com.cirava.contract.v1.CreateInvitationResponse
import com.cirava.contract.v1.DrivingPresenceRequest
import com.cirava.contract.v1.InvitationTokenRequest
import com.cirava.contract.v1.SessionGrant
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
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
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/**
 * Driving mode shared with a circle, across phones (2026-10-31). Before this the grant lived only on
 * the driver's phone, and "this circle can see when you're in driving mode" reached nobody.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DrivingPresenceFlowTest {

    private val sink = LocalSinkEmailProvider()
    private val clock = MutableClock()
    private val backend: Backend = TestInfra.backend(clock, email = sink)
    private val json = IdentityClient.json

    @BeforeEach
    fun clean() { runBlocking { TestInfra.clear(backend.db) }; TestInfra.clearRedis(); sink.clear() }

    @AfterAll
    fun close() = backend.close()

    private suspend fun signIn(client: HttpClient, name: String) =
        IdentityClient.signIn(client, sink, "$name@example.com", IdentityClient.device("device-drive-$name-1", name)).session

    private suspend fun <T> HttpClient.mutate(path: String, grant: SessionGrant, serializer: KSerializer<T>? = null, body: T? = null): HttpResponse =
        post(path) {
            auth(grant); header("Idempotency-Key", UUID.randomUUID().toString()); contentType(ContentType.Application.Json)
            setBody(if (serializer != null && body != null) json.encodeToString(serializer, body) else "{}")
        }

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

    private suspend fun HttpClient.presence(grant: SessionGrant, body: DrivingPresenceRequest): HttpResponse =
        put("/v1/driving/presence") { auth(grant); contentType(ContentType.Application.Json); setBody(json.encodeToString(DrivingPresenceRequest.serializer(), body)) }

    private suspend fun HttpClient.driving(grant: SessionGrant, circle: String): HttpResponse = get("/v1/circles/$circle/driving") { auth(grant) }

    @Test
    fun `a circle the driver chose sees when they are driving, and stops seeing it when they make it private`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val circle = client.family(ana, ben)

        // Nothing shared: Ben's circle shows nobody's driving.
        val before = client.driving(ben, circle)
        assertEquals(HttpStatusCode.OK, before.status, before.bodyAsText())
        assertTrue(before.parse(CircleDrivingResponse.serializer()).members.isEmpty())

        val since = clock.instant()
        assertEquals(HttpStatusCode.NoContent, client.presence(ana, DrivingPresenceRequest(circle, active = true, since = since)).status)
        val driving = client.driving(ben, circle).parse(CircleDrivingResponse.serializer()).members.single()
        assertEquals(ana.accountId, driving.accountId)
        assertTrue(driving.active)
        assertEquals(since, driving.since)
        // The driver does not read themselves back as somebody else.
        assertTrue(client.driving(ana, circle).parse(CircleDrivingResponse.serializer()).members.isEmpty())

        // Driving ended: still shared, not driving.
        client.presence(ana, DrivingPresenceRequest(circle, active = false))
        assertEquals(false, client.driving(ben, circle).parse(CircleDrivingResponse.serializer()).members.single().active)

        // Private again: Ben's phone sees nothing at all.
        client.presence(ana, DrivingPresenceRequest(null, active = true, since = since))
        assertTrue(client.driving(ben, circle).parse(CircleDrivingResponse.serializer()).members.isEmpty())
    }

    @Test
    fun `nobody outside the circle can read it, and nobody can share with a circle they are not in`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben"); val eve = signIn(client, "eve")
        val circle = client.family(ana, ben)
        client.presence(ana, DrivingPresenceRequest(circle, active = true, since = clock.instant()))

        assertEquals(HttpStatusCode.NotFound, client.driving(eve, circle).status)
        val refused = client.presence(eve, DrivingPresenceRequest(circle, active = true, since = clock.instant()))
        assertEquals(HttpStatusCode.Forbidden, refused.status)
        assertTrue(refused.bodyAsText().contains("DrivingNotAMember"))
        // An active state without a start, or a start without being active, is a bug, not a state.
        assertEquals(HttpStatusCode.BadRequest, client.presence(ana, DrivingPresenceRequest(circle, active = true, since = null)).status)
    }

    @Test
    fun `leaving the circle ends what it can see`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val circle = client.family(ana, ben)
        client.presence(ben, DrivingPresenceRequest(circle, active = true, since = clock.instant()))
        assertEquals(1, client.driving(ana, circle).parse(CircleDrivingResponse.serializer()).members.size)

        assertEquals(HttpStatusCode.OK, client.mutate<Unit>("/v1/circles/$circle/leave", ben).status)
        assertTrue(client.driving(ana, circle).parse(CircleDrivingResponse.serializer()).members.isEmpty())
    }
}
