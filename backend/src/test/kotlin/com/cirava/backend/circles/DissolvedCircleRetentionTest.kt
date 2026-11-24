package com.cirava.backend.circles

import com.cirava.backend.Backend
import com.cirava.backend.events.OutboxRetention
import com.cirava.backend.notifications.LocalSinkEmailProvider
import com.cirava.backend.testing.IdentityClient
import com.cirava.backend.testing.IdentityClient.auth
import com.cirava.backend.testing.IdentityClient.parse
import com.cirava.backend.testing.MutableClock
import com.cirava.backend.testing.TestInfra
import com.cirava.contract.v1.CircleLimits
import com.cirava.contract.v1.CircleMutationResponse
import com.cirava.contract.v1.ConversationResponseBody
import com.cirava.contract.v1.CreateAnnouncementRequest
import com.cirava.contract.v1.CreateCircleRequest
import com.cirava.contract.v1.CreateInvitationRequest
import com.cirava.contract.v1.CreateInvitationResponse
import com.cirava.contract.v1.CreateLocationGrantRequest
import com.cirava.contract.v1.CreateShoppingItemRequest
import com.cirava.contract.v1.CreateShoppingListRequest
import com.cirava.contract.v1.CreateTaskRequest
import com.cirava.contract.v1.InvitationTokenRequest
import com.cirava.contract.v1.SendMessageRequest
import com.cirava.contract.v1.SessionGrant
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.KSerializer
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.time.Duration
import java.util.UUID

/**
 * A dissolved circle goes, with everything in it, thirty days later — and nothing else goes with it.
 * The deletion cannot be undone, so most of this is about what must survive.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DissolvedCircleRetentionTest {
    private val sink = LocalSinkEmailProvider()
    private val clock = MutableClock()
    private val backend: Backend = TestInfra.backend(clock, email = sink)
    private val json = IdentityClient.json
    private val retention = Duration.ofDays(CircleLimits.DISSOLVED_RETENTION_DAYS)

    @BeforeEach
    fun clean() { runBlocking { TestInfra.clear(backend.db) }; TestInfra.clearRedis(); sink.clear() }

    @AfterAll
    fun close() = backend.close()

    private suspend fun signIn(client: HttpClient, name: String) =
        IdentityClient.signIn(client, sink, "$name@example.com", IdentityClient.device("device-purge-$name-1", name)).session

    private suspend fun <T> HttpClient.send(path: String, grant: SessionGrant, serializer: KSerializer<T>? = null, body: T? = null): HttpResponse {
        val r = post(path) {
            auth(grant); header("Idempotency-Key", UUID.randomUUID().toString()); contentType(ContentType.Application.Json)
            setBody(if (serializer != null && body != null) json.encodeToString(serializer, body) else "{}")
        }
        assertTrue(r.status.value in 200..299, "$path: ${r.status} ${r.bodyAsText().take(300)}")
        return r
    }

    private suspend fun HttpClient.circle(owner: SessionGrant, name: String, other: SessionGrant): String {
        val id = send("/v1/circles", owner, CreateCircleRequest.serializer(), CreateCircleRequest(name, "Permanent")).parse(CircleMutationResponse.serializer()).view.circle.circleId
        val inv = send("/v1/circles/$id/invitations", owner, CreateInvitationRequest.serializer(), CreateInvitationRequest(other.accountId)).parse(CreateInvitationResponse.serializer())
        send("/v1/invitations/accept", other, InvitationTokenRequest.serializer(), InvitationTokenRequest(inv.token))
        return id
    }

    /** A circle with something in as many of its tables as the API reaches. */
    private suspend fun HttpClient.fill(circle: String, ana: SessionGrant, ben: SessionGrant, tag: String) {
        send("/v1/circles/$circle/tasks", ana, CreateTaskRequest.serializer(), CreateTaskRequest(UUID.randomUUID().toString(), "$tag task"))
        val list = UUID.randomUUID().toString()
        send("/v1/circles/$circle/shopping", ana, CreateShoppingListRequest.serializer(), CreateShoppingListRequest(list, "$tag list"))
        send("/v1/shopping/$list/items", ana, CreateShoppingItemRequest.serializer(), CreateShoppingItemRequest(UUID.randomUUID().toString(), "$tag item"))
        send("/v1/circles/$circle/announcements", ana, CreateAnnouncementRequest.serializer(), CreateAnnouncementRequest(UUID.randomUUID().toString(), "$tag note"))
        send("/v1/circles/$circle/location-grants", ana, CreateLocationGrantRequest.serializer(), CreateLocationGrantRequest(ben.accountId, null))
        val conversation = send<Unit>("/v1/circles/$circle/conversation", ana).parse(ConversationResponseBody.serializer()).conversation.conversationId
        send("/v1/conversations/$conversation/messages", ana, SendMessageRequest.serializer(), SendMessageRequest(UUID.randomUUID().toString(), UUID.randomUUID().toString(), "$tag words", clock.instant()))
    }

    private suspend fun count(sql: String, vararg args: Any?): Int = backend.db.read { tx -> tx.queryOne(sql, *args) { it.getInt(1) } ?: 0 }

    /** Every row of every table, so "nothing else changed" can be said of all of them at once. */
    private suspend fun rows(): Map<String, Int> = backend.db.read { tx ->
        tx.query("SELECT table_name FROM information_schema.tables WHERE table_schema = 'public' AND table_type = 'BASE TABLE' AND table_name NOT IN ('flyway_schema_history', 'spatial_ref_sys')") { it.getString(1) }
            .associateWith { t -> tx.queryOne("SELECT count(*) FROM $t") { it.getInt(1) } ?: 0 }
    }

    /** Every `table.column` holding [needle] anywhere in its text form. */
    private suspend fun traces(needle: String): Set<String> = backend.db.read { tx ->
        tx.query(
            """SELECT c.table_name, c.column_name FROM information_schema.columns c
               JOIN information_schema.tables t ON t.table_name = c.table_name AND t.table_schema = c.table_schema
               WHERE c.table_schema = 'public' AND t.table_type = 'BASE TABLE' AND c.table_name NOT IN ('flyway_schema_history', 'spatial_ref_sys')
                 AND c.data_type IN ('uuid', 'text', 'jsonb', 'json', 'ARRAY', 'character varying')"""
        ) { it.getString(1) to it.getString(2) }
            .filter { (table, column) -> (tx.queryOne("SELECT count(*) FROM $table WHERE \"$column\"::text ILIKE ?", "%$needle%") { it.getInt(1) } ?: 0) > 0 }
            .map { (t, c) -> "$t.$c" }.toSet()
    }

    @Test
    fun `a dissolved circle goes with everything in it after thirty days, and not a minute before`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val gone = client.circle(ana, "Old house", ben); client.fill(gone, ana, ben, "Gone")
        client.send<Unit>("/v1/circles/$gone/dissolve", ana)

        clock.advance(retention.seconds - 60)
        assertEquals(0, backend.circles.purgeDissolved(retention))
        assertEquals(1, count("SELECT count(*) FROM tasks WHERE title = 'Gone task'"))

        clock.advance(60)
        assertEquals(1, backend.circles.purgeDissolved(retention))
        assertEquals(0, backend.circles.purgeDissolved(retention), "once")
        // The delivery machinery has its own, shorter, retention; let it run as production does.
        backend.idempotency.purgeExpired()
        backend.db.transaction { tx -> OutboxRetention.prune(tx, clock.instant()) }
        backend.db.transaction { tx -> tx.execute("DELETE FROM outbox_events") } // undelivered in this test: no dispatcher runs
        assertEquals(setOf("location_audit.circle_id"), traces(gone), "only the record of who shared with whom keeps the id")
        for (words in listOf("Gone task", "Gone list", "Gone item", "Gone note", "Gone words", "Old house")) assertEquals(emptySet<String>(), traces(words), words)
        // The people are still here.
        assertEquals(2, count("SELECT count(*) FROM accounts"))
        assertEquals(2, count("SELECT count(*) FROM devices"))
    }

    @Test
    fun `nothing of a live circle, an expired one, or a private conversation is touched`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val live = client.circle(ana, "Family", ben); client.fill(live, ana, ben, "Live")
        val expired = client.circle(ana, "A trip", ben); client.fill(expired, ana, ben, "Trip")
        val direct = client.send<Unit>("/v1/conversations/direct/${ben.accountId}", ana).parse(ConversationResponseBody.serializer()).conversation.conversationId
        client.send("/v1/conversations/$direct/messages", ana, SendMessageRequest.serializer(), SendMessageRequest(UUID.randomUUID().toString(), UUID.randomUUID().toString(), "Just us", clock.instant()))
        backend.db.transaction { tx -> tx.execute("UPDATE circles SET lifecycle = 'expired' WHERE id = ?", UUID.fromString(expired)) }
        val before = rows()

        clock.advance(Duration.ofDays(4_000).seconds)
        assertEquals(0, backend.circles.purgeDissolved(retention))
        assertEquals(before, rows(), "not one row in any table")
    }

    @Test
    fun `a dissolved circle goes alone, beside one that stays`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val stays = client.circle(ana, "Family", ben); client.fill(stays, ana, ben, "Stay")
        val staying = rows()
        val gone = client.circle(ana, "Old house", ben); client.fill(gone, ana, ben, "Gone")
        client.send<Unit>("/v1/circles/$gone/dissolve", ana)
        clock.advance(retention.seconds)
        assertEquals(1, backend.circles.purgeDissolved(retention))

        val after = rows()
        for (table in listOf("circles", "memberships", "invitations", "circle_events", "tasks", "shopping_lists", "shopping_items", "announcements", "conversations", "conversation_members", "messages", "location_grants").filter { it in staying }) {
            assertEquals(staying[table], after[table], table)
        }
        assertEquals(1, count("SELECT count(*) FROM messages WHERE body = 'Stay words'"))
        assertEquals(1, count("SELECT count(*) FROM location_grants WHERE circle_id = ?", UUID.fromString(stays)))
    }

    @Test
    fun `a circle with anybody still in it is never deleted, whatever its own row says`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val odd = client.circle(ana, "Odd", ben); client.fill(odd, ana, ben, "Odd")
        // A row that contradicts itself: dissolved, with its members still active.
        backend.db.transaction { tx -> tx.execute("UPDATE circles SET lifecycle = 'dissolved' WHERE id = ?", UUID.fromString(odd)) }
        clock.advance(Duration.ofDays(4_000).seconds)
        assertEquals(0, backend.circles.purgeDissolved(retention))
        assertEquals(1, count("SELECT count(*) FROM tasks WHERE title = 'Odd task'"))
    }
}
