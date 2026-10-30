package com.cirava.backend.api

import com.cirava.backend.api.IdempotencyStore.Claim
import com.cirava.backend.persistence.Db
import com.cirava.backend.testing.MutableClock
import com.cirava.backend.testing.TestInfra
import com.cirava.backend.testing.TestRoutes
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.time.Duration

/** Idempotent mutations end to end: the store's state machine, then the HTTP helper over it. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class IdempotencyTest {
    private val clock = MutableClock()
    private val db: Db = TestInfra.openDb()
    private val store = IdempotencyStore(db, clock, retention = Duration.ofHours(24))
    private val hashA = "a".repeat(64)
    private val hashB = "b".repeat(64)

    @BeforeEach
    fun clean() { runBlocking { TestInfra.clear(db) } }

    @AfterAll
    fun close() = db.close()

    @Test
    fun `first claim is owned, a completed claim replays, a different request conflicts`() = runBlocking<Unit> {
        assertEquals(Claim.Owned, store.claim("acct-1", "key-00000001", hashA))
        assertEquals(Claim.Conflict, store.claim("acct-1", "key-00000001", hashA), "in flight: not yet completed")
        store.complete("acct-1", "key-00000001", 201, """{"id":"x"}""", "application/json")
        val replay = store.claim("acct-1", "key-00000001", hashA)
        assertTrue(replay is Claim.Replay)
        assertEquals(Triple(201, """{"id":"x"}""", "application/json"), (replay as Claim.Replay).stored.let { Triple(it.status, it.body, it.contentType) })
        assertEquals(Claim.Conflict, store.claim("acct-1", "key-00000001", hashB), "same key, different request")
    }

    @Test
    fun `keys are scoped so another actor's identical key is independent`() = runBlocking<Unit> {
        assertEquals(Claim.Owned, store.claim("acct-1", "shared-key-1", hashA))
        assertEquals(Claim.Owned, store.claim("acct-2", "shared-key-1", hashA))
    }

    @Test
    fun `release lets a retry own a key whose operation threw`() = runBlocking<Unit> {
        assertEquals(Claim.Owned, store.claim("acct-1", "key-00000002", hashA))
        store.release("acct-1", "key-00000002")
        assertEquals(Claim.Owned, store.claim("acct-1", "key-00000002", hashA))
        store.complete("acct-1", "key-00000002", 200, "{}", "application/json")
        store.release("acct-1", "key-00000002")
        assertTrue(store.claim("acct-1", "key-00000002", hashA) is Claim.Replay, "release never discards a completed outcome")
    }

    @Test
    fun `an expired key is owned again and purge removes it`() = runBlocking<Unit> {
        assertEquals(Claim.Owned, store.claim("acct-1", "key-00000003", hashA))
        store.complete("acct-1", "key-00000003", 200, "{}", "application/json")
        clock.advance(23 * 3600)
        assertTrue(store.claim("acct-1", "key-00000003", hashA) is Claim.Replay)
        clock.advance(2 * 3600)
        assertEquals(Claim.Owned, store.claim("acct-1", "key-00000003", hashB), "after retention the key is free, even for a different request")
        assertEquals(Claim.Conflict, store.claim("acct-1", "key-00000003", hashB), "and now in flight again")
        clock.advance(25 * 3600)
        assertEquals(1, store.purgeExpired())
        assertEquals(0, store.purgeExpired())
    }

    @Test
    fun `an attempt that died mid-flight is taken over after the lease, never before`() = runBlocking<Unit> {
        val scope = "lease-" + java.util.UUID.randomUUID()
        assertEquals(IdempotencyStore.Claim.Owned, store.claim(scope, "key-lease-1", hashA))
        // No complete(), no release(): the process died. Inside the lease the key is still in flight.
        clock.advance(IdempotencyStore.IN_FLIGHT_LEASE.seconds - 1)
        assertEquals(IdempotencyStore.Claim.Conflict, store.claim(scope, "key-lease-1", hashA))
        assertEquals(IdempotencyStore.Claim.Conflict, store.claim(scope, "key-lease-1", hashB), "a different request never takes it over")
        clock.advance(2)
        assertEquals(IdempotencyStore.Claim.Owned, store.claim(scope, "key-lease-1", hashA))
        assertEquals(IdempotencyStore.Claim.Conflict, store.claim(scope, "key-lease-1", hashA), "the new attempt holds a fresh lease")
    }

    @Test
    fun `concurrent claims of one key yield exactly one owner`() = runBlocking<Unit> {
        val results = (1..16).map { async(Dispatchers.IO) { store.claim("acct-9", "key-race-0001", hashA) } }.awaitAll()
        assertEquals(1, results.count { it == Claim.Owned })
        assertEquals(15, results.count { it == Claim.Conflict })
    }

    @Test
    fun `over HTTP a retried request replays the first response without re-running the operation`() {
        val backend = TestInfra.backend(clock)
        val routes = TestRoutes(backend, RateLimitPolicy("idem-test", 100, Duration.ofMinutes(1)))
        try {
            TestInfra.app(backend, routes = { routes.install(this) }) {
                val first = client.post("/v1/_test/idem") { contentType(ContentType.Application.Json); header("Idempotency-Key", "client-key-0001"); setBody("""{"a":1}""") }
                assertEquals(HttpStatusCode.Created, first.status)
                assertEquals("""{"n":1}""", first.bodyAsText())

                val retry = client.post("/v1/_test/idem") { contentType(ContentType.Application.Json); header("Idempotency-Key", "client-key-0001"); setBody("""{"a":1}""") }
                assertEquals(HttpStatusCode.Created, retry.status)
                assertEquals("""{"n":1}""", retry.bodyAsText())
                assertEquals(ContentType.Application.Json, retry.contentType()?.withoutParameters())
                assertEquals(1, routes.idempotentRuns.get())

                val different = client.post("/v1/_test/idem") { contentType(ContentType.Application.Json); header("Idempotency-Key", "client-key-0001"); setBody("""{"a":2}""") }
                assertEquals(HttpStatusCode.Conflict, different.status)
                assertEquals("Conflict", Json.parseToJsonElement(different.bodyAsText()).jsonObject["error"]!!.jsonObject["code"]!!.jsonPrimitive.content)

                val missing = client.post("/v1/_test/idem") { contentType(ContentType.Application.Json); setBody("""{"a":1}""") }
                assertEquals(HttpStatusCode.BadRequest, missing.status)
                val short = client.post("/v1/_test/idem") { contentType(ContentType.Application.Json); header("Idempotency-Key", "abc"); setBody("""{"a":1}""") }
                assertEquals(HttpStatusCode.BadRequest, short.status)
                val badChars = client.post("/v1/_test/idem") { contentType(ContentType.Application.Json); header("Idempotency-Key", "has space in it"); setBody("""{"a":1}""") }
                assertEquals(HttpStatusCode.BadRequest, badChars.status)
                assertEquals(1, routes.idempotentRuns.get(), "rejected requests never reach the operation")

                val optional = client.post("/v1/_test/idem-optional") { contentType(ContentType.Application.Json); setBody("""{"a":1}""") }
                assertEquals(HttpStatusCode.OK, optional.status)
                assertEquals(2, routes.idempotentRuns.get(), "a route may make the key optional")
            }
        } finally {
            backend.close()
        }
    }

    @Test
    fun `over HTTP an operation that throws releases the key so the retry can succeed`() {
        val backend = TestInfra.backend(clock)
        val routes = TestRoutes(backend, RateLimitPolicy("idem-test-2", 100, Duration.ofMinutes(1)))
        try {
            TestInfra.app(backend, routes = { routes.install(this) }) {
                val first = client.post("/v1/_test/idem-fails-once") { contentType(ContentType.Application.Json); header("Idempotency-Key", "client-key-0002"); setBody("{}") }
                assertEquals(HttpStatusCode.InternalServerError, first.status)
                assertEquals("InternalError", Json.parseToJsonElement(first.bodyAsText()).jsonObject["error"]!!.jsonObject["code"]!!.jsonPrimitive.content)
                val retry = client.post("/v1/_test/idem-fails-once") { contentType(ContentType.Application.Json); header("Idempotency-Key", "client-key-0002"); setBody("{}") }
                assertEquals(HttpStatusCode.Created, retry.status)
                assertEquals("""{"recovered":true}""", retry.bodyAsText())
                assertEquals(2, routes.failingRuns.get())
            }
        } finally {
            backend.close()
        }
    }
}
