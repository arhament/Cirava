package com.cirava.backend.circles

import com.cirava.backend.Backend
import com.cirava.backend.api.IdempotencyStore
import com.cirava.backend.notifications.LocalSinkEmailProvider
import com.cirava.backend.testing.IdentityClient
import com.cirava.backend.testing.IdentityClient.auth
import com.cirava.backend.testing.IdentityClient.parse
import com.cirava.backend.testing.MutableClock
import com.cirava.backend.testing.TestInfra
import com.cirava.contract.v1.CircleMutationResponse
import com.cirava.contract.v1.CreateCircleRequest
import com.cirava.contract.v1.SessionGrant
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/**
 * The window the Phase 22 drills named (docs/ops/drills.md): the circle is committed, then the
 * process dies before the idempotency outcome is recorded. After the lease, the client's retry owns
 * the key again and runs the operation again. It must answer with the circle already made, not make
 * a second one. Reproduced here by putting the key in exactly the state such a crash leaves.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CircleCreateCrashWindowTest {
    private val sink = LocalSinkEmailProvider()
    private val clock = MutableClock()
    private val backend: Backend = TestInfra.backend(clock, email = sink)
    private val json = IdentityClient.json

    @BeforeEach
    fun clean() { runBlocking { TestInfra.clear(backend.db) }; sink.clear() }

    @AfterAll
    fun close() = backend.close()

    private suspend fun HttpClient.create(grant: SessionGrant, key: String, name: String): HttpResponse = post("/v1/circles") {
        auth(grant); header("Idempotency-Key", key); contentType(ContentType.Application.Json)
        setBody(json.encodeToString(CreateCircleRequest.serializer(), CreateCircleRequest(name, "Permanent")))
    }

    private suspend fun circlesOf(account: String): Int = backend.db.read { tx ->
        tx.queryOne("SELECT count(*) FROM circles WHERE created_by = ?", UUID.fromString(account)) { it.getInt(1) }!!
    }

    @Test
    fun aRetryAfterACrashBeforeTheOutcomeWasRecorded_answersWithTheSameCircle() = TestInfra.app(backend) {
        val ana = IdentityClient.signIn(client, sink, "ana@example.com", IdentityClient.device("device-crash-ana-1", "ana")).session
        val first = client.create(ana, "create-family-0001", "Family")
        assertEquals(HttpStatusCode.Created, first.status)
        val made = first.parse(CircleMutationResponse.serializer()).view.circle.circleId

        // The crash: the circle is committed, the key is claimed, its outcome was never written.
        val erased = backend.db.transaction { tx ->
            tx.execute("UPDATE idempotency_keys SET status_code = NULL, response_body = NULL, content_type = NULL WHERE scope = ? AND idem_key = ?", ana.accountId, "create-family-0001")
        }
        assertEquals(1, erased, "the test must really put the key in the crashed state")
        clock.advance(IdempotencyStore.IN_FLIGHT_LEASE.seconds + 1)

        val retry = client.create(ana, "create-family-0001", "Family")
        assertEquals(HttpStatusCode.Created, retry.status)
        assertEquals(made, retry.parse(CircleMutationResponse.serializer()).view.circle.circleId, "the retry answers with the circle the first attempt made")
        assertEquals(1, circlesOf(ana.accountId), "exactly one circle exists")
    }

    @Test
    fun differentKeys_stillMakeDifferentCircles_andAnotherPersonsKeyNeverFindsYours() = TestInfra.app(backend) {
        val ana = IdentityClient.signIn(client, sink, "ana@example.com", IdentityClient.device("device-crash-ana-1", "ana")).session
        val ben = IdentityClient.signIn(client, sink, "ben@example.com", IdentityClient.device("device-crash-ben-1", "ben")).session
        val a1 = client.create(ana, "create-key-000001", "Family").parse(CircleMutationResponse.serializer()).view.circle.circleId
        val a2 = client.create(ana, "create-key-000002", "Friends").parse(CircleMutationResponse.serializer()).view.circle.circleId
        assertNotEquals(a1, a2)
        // Ben using the same key string is a different request entirely: his own circle, never Ana's.
        val b1 = client.create(ben, "create-key-000001", "Family").parse(CircleMutationResponse.serializer()).view.circle.circleId
        assertNotEquals(a1, b1)
        assertEquals(2, circlesOf(ana.accountId))
        assertEquals(1, circlesOf(ben.accountId))
    }
}
