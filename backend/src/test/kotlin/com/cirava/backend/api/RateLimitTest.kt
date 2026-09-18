package com.cirava.backend.api

import com.cirava.backend.persistence.RedisStore
import com.cirava.backend.testing.TestInfra
import com.cirava.backend.testing.TestRoutes
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import java.time.Duration
import java.util.UUID

/** Redis-backed fixed-window limits: allowed up to the limit, refused past it, and safe when Redis is gone. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RateLimitTest {
    private val redis: RedisStore = TestInfra.openRedis()
    private val limiter = RateLimiter(redis)

    @AfterAll
    fun close() = redis.close()

    private fun policy(limit: Long = 3, window: Duration = Duration.ofMinutes(1), failClosed: Boolean = true) =
        RateLimitPolicy("t-" + UUID.randomUUID().toString().take(8), limit, window, failClosed)

    @Test
    fun `hits up to the limit pass and the next is refused with a retry hint`() = runBlocking<Unit> {
        val p = policy(limit = 3)
        repeat(3) { limiter.check(p, "10.0.0.1") }
        val refused = assertThrows<ApiException> { limiter.check(p, "10.0.0.1") }
        assertEquals(ErrorCode.RateLimited, refused.code)
        assertTrue(refused.retryAfterSeconds!! in 1..61, "retry-after within the window: ${refused.retryAfterSeconds}")
        // A different subject has its own bucket; the refused one stays refused.
        limiter.check(p, "10.0.0.2")
        assertThrows<ApiException> { limiter.check(p, "10.0.0.1") }
    }

    @Test
    fun `the window expires because the counter carries the policy ttl`() = runBlocking<Unit> {
        val p = policy(limit = 5, window = Duration.ofSeconds(30))
        limiter.check(p, "subject-a")
        val key = "rl:${p.name}:${com.cirava.backend.infrastructure.sha256Hex("subject-a").take(32)}"
        val ttl = redis.ttlMillis(key)
        assertTrue(ttl in 1..30_000, "ttl set on first hit: $ttl")
        assertEquals("1", redis.get(key))
    }

    @Test
    fun `subjects are hashed and the raw address never becomes a key`() = runBlocking<Unit> {
        val p = policy()
        limiter.check(p, "203.0.113.7")
        val key = "rl:${p.name}:${com.cirava.backend.infrastructure.sha256Hex("203.0.113.7").take(32)}"
        assertNotNull(redis.get(key))
        assertEquals(null, redis.get("rl:${p.name}:203.0.113.7"))
    }

    @Test
    fun `without Redis a fail-closed policy refuses and a fail-open policy allows`() = runBlocking<Unit> {
        val dead = TestInfra.deadRedis()
        try {
            val darkLimiter = RateLimiter(dead)
            val refused = assertThrows<ApiException> { darkLimiter.check(policy(failClosed = true), "x") }
            assertEquals(ErrorCode.Unavailable, refused.code)
            assertEquals(5L, refused.retryAfterSeconds)
            darkLimiter.check(policy(failClosed = false), "x")
        } finally {
            dead.close()
        }
    }

    @Test
    fun `a rate-limited route answers 429 with the envelope and Retry-After`() {
        val backend = TestInfra.backend()
        val routes = TestRoutes(backend, RateLimitPolicy("http-" + UUID.randomUUID().toString().take(8), 2, Duration.ofMinutes(1)))
        try {
            TestInfra.app(backend, routes = { routes.install(this) }) {
                assertEquals(HttpStatusCode.OK, client.get("/v1/_test/limited").status)
                assertEquals(HttpStatusCode.OK, client.get("/v1/_test/limited").status)
                val third = client.get("/v1/_test/limited")
                assertEquals(HttpStatusCode.TooManyRequests, third.status)
                assertNotNull(third.headers["Retry-After"])
                val error = Json.parseToJsonElement(third.bodyAsText()).jsonObject["error"]!!.jsonObject
                assertEquals("RateLimited", error["code"]!!.jsonPrimitive.content)
                assertEquals(third.headers["X-Request-Id"], error["requestId"]!!.jsonPrimitive.content)
                // Off a proxy, a client-supplied X-Forwarded-For does not buy a fresh bucket.
                val spoofed = client.get("/v1/_test/limited") { header("X-Forwarded-For", "198.51.100.9") }
                assertEquals(HttpStatusCode.TooManyRequests, spoofed.status)
                // Other routes are untouched.
                assertEquals(HttpStatusCode.OK, client.get("/v1/meta").status)
            }
        } finally {
            backend.close()
        }
    }

    @Test
    fun `behind the platform proxy the last forwarded address is the subject`() {
        val backend = TestInfra.backend(behindTls = true)
        val routes = TestRoutes(backend, RateLimitPolicy("proxy-" + UUID.randomUUID().toString().take(8), 1, Duration.ofMinutes(1)))
        try {
            TestInfra.app(backend, routes = { routes.install(this) }) {
                assertEquals(HttpStatusCode.OK, client.get("/v1/_test/limited") { header("X-Forwarded-For", "198.51.100.1, 203.0.113.50") }.status)
                assertEquals(HttpStatusCode.TooManyRequests, client.get("/v1/_test/limited") { header("X-Forwarded-For", "198.51.100.2, 203.0.113.50") }.status,
                    "changing the client-supplied first hop changes nothing")
                assertEquals(HttpStatusCode.OK, client.get("/v1/_test/limited") { header("X-Forwarded-For", "198.51.100.1, 203.0.113.51") }.status,
                    "the proxy-appended peer is the subject")
            }
        } finally {
            backend.close()
        }
    }
}
