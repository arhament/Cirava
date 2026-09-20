package com.cirava.backend.api

import com.cirava.backend.Backend
import com.cirava.backend.testing.TestInfra
import com.cirava.backend.testing.TestRoutes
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.time.Duration
import java.util.UUID

/**
 * The contract every client is written against (docs/adr/0032): health, `/v1`, the
 * error envelope on every failure path, request ids, and the security headers —
 * checked on the real plugin graph over real dependencies.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ApiContractTest {
    private lateinit var backend: Backend
    private lateinit var routes: TestRoutes

    @BeforeAll
    fun start() {
        backend = TestInfra.backend(maxBodyBytes = 4096)
        routes = TestRoutes(backend, RateLimitPolicy("contract", 1000, Duration.ofMinutes(1)))
    }

    @AfterAll
    fun stop() = backend.close()

    private fun app(block: suspend io.ktor.server.testing.ApplicationTestBuilder.() -> Unit) = TestInfra.app(backend, routes = { routes.install(this) }, block = block)

    private suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

    private suspend fun HttpResponse.error(): JsonObject {
        assertEquals(ContentType.Application.Json, contentType()?.withoutParameters())
        val body = json()
        assertEquals(setOf("error"), body.keys, "envelope has exactly one top-level key")
        val error = body["error"]!!.jsonObject
        assertEquals(setOf("code", "message", "requestId"), error.keys)
        assertEquals(headers["X-Request-Id"], error["requestId"]!!.jsonPrimitive.content)
        val text = bodyAsText()
        assertFalse(text.contains("Exception") || text.contains("\tat ") || text.contains("kotlin.") || text.contains("io.ktor"), "no internals leak: $text")
        return error
    }

    @Test
    fun `liveness and readiness answer with a fixed shape and no configuration`() = app {
        val live = client.get("/health/live")
        assertEquals(HttpStatusCode.OK, live.status)
        assertEquals("ok", live.json()["status"]!!.jsonPrimitive.content)

        val ready = client.get("/health/ready")
        assertEquals(HttpStatusCode.OK, ready.status)
        val body = ready.json()
        assertEquals("ok", body["status"]!!.jsonPrimitive.content)
        val components = body["components"]!!.jsonObject
        assertEquals(mapOf("database" to "ok", "redis" to "ok"), components.mapValues { it.value.jsonPrimitive.content })
        val text = ready.bodyAsText()
        assertFalse(text.contains("jdbc") || text.contains("redis://") || text.contains("password"), "readiness reveals nothing: $text")
    }

    @Test
    fun `readiness reports a dependency that has gone away`() {
        val dead = TestInfra.deadRedis()
        val degraded = TestInfra.backend(redis = dead)
        try {
            TestInfra.app(degraded) {
                val ready = client.get("/health/ready")
                assertEquals(HttpStatusCode.ServiceUnavailable, ready.status)
                val body = ready.json()
                assertEquals("unavailable", body["status"]!!.jsonPrimitive.content)
                assertEquals("ok", body["components"]!!.jsonObject["database"]!!.jsonPrimitive.content)
                assertEquals("unavailable", body["components"]!!.jsonObject["redis"]!!.jsonPrimitive.content)
                assertEquals(HttpStatusCode.OK, client.get("/health/live").status, "liveness is about the process, not its dependencies")
            }
        } finally {
            degraded.close()
        }
    }

    @Test
    fun `v1 meta names the version and the service`() = app {
        val meta = client.get("/v1/meta")
        assertEquals(HttpStatusCode.OK, meta.status)
        assertEquals(mapOf("api" to "v1", "service" to "cirava-backend-test", "realtime" to "websocket"), meta.json().mapValues { it.value.jsonPrimitive.content })
    }

    @Test
    fun `unknown routes and methods answer NotFound in the envelope`() = app {
        val missing = client.get("/v1/nothing-here")
        assertEquals(HttpStatusCode.NotFound, missing.status)
        assertEquals("NotFound", missing.error()["code"]!!.jsonPrimitive.content)
        val wrongMethod = client.delete("/health/live")
        assertEquals(HttpStatusCode.MethodNotAllowed, wrongMethod.status)
        assertEquals("NotFound", wrongMethod.error()["code"]!!.jsonPrimitive.content)
        val v2 = client.get("/v2/meta")
        assertEquals(HttpStatusCode.NotFound, v2.status)
    }

    @Test
    fun `bodies that are not the declared JSON answer ValidationFailed`() = app {
        val malformed = client.post("/v1/_test/echo") { contentType(ContentType.Application.Json); setBody("""{"text": """) }
        assertEquals(HttpStatusCode.BadRequest, malformed.status)
        assertEquals("ValidationFailed", malformed.error()["code"]!!.jsonPrimitive.content)

        val wrongShape = client.post("/v1/_test/echo") { contentType(ContentType.Application.Json); setBody("""{"other": 1}""") }
        assertEquals(HttpStatusCode.BadRequest, wrongShape.status)
        assertEquals("ValidationFailed", wrongShape.error()["code"]!!.jsonPrimitive.content)

        val unknownKey = client.post("/v1/_test/echo") { contentType(ContentType.Application.Json); setBody("""{"text":"hi","extra":true}""") }
        assertEquals(HttpStatusCode.BadRequest, unknownKey.status, "unknown keys are refused: a typo never silently drops a field")

        val notJson = client.post("/v1/_test/echo") { contentType(ContentType.Text.Plain); setBody("text=hi") }
        assertEquals(HttpStatusCode.UnsupportedMediaType, notJson.status)
        assertEquals("ValidationFailed", notJson.error()["code"]!!.jsonPrimitive.content)

        val fine = client.post("/v1/_test/echo") { contentType(ContentType.Application.Json); setBody("""{"text":"hello"}""") }
        assertEquals(HttpStatusCode.OK, fine.status)
        assertEquals("""{"length":5}""", fine.bodyAsText())
    }

    @Test
    fun `a declared body over the ceiling is refused before it is read`() = app {
        val big = client.post("/v1/_test/echo") {
            contentType(ContentType.Application.Json)
            // A string body carries its Content-Length; 5 KiB against a 4 KiB ceiling.
            setBody("""{"text":"${"x".repeat(5 * 1024)}"}""")
        }
        assertEquals(HttpStatusCode.PayloadTooLarge, big.status)
        assertEquals("PayloadTooLarge", big.error()["code"]!!.jsonPrimitive.content)
    }

    @Test
    fun `an unexpected failure answers InternalError with only the request id`() = app {
        val boom = client.get("/v1/_test/boom")
        assertEquals(HttpStatusCode.InternalServerError, boom.status)
        val error = boom.error()
        assertEquals("InternalError", error["code"]!!.jsonPrimitive.content)
        assertFalse(boom.bodyAsText().contains("internal detail"), "the exception message never reaches the client")
    }

    @Test
    fun `request ids are echoed when well-formed and minted otherwise`() = app {
        val supplied = "trace-" + UUID.randomUUID().toString()
        val echoed = client.get("/v1/meta") { header("X-Request-Id", supplied) }
        assertEquals(supplied, echoed.headers["X-Request-Id"])

        val minted = client.get("/v1/meta")
        val id = minted.headers["X-Request-Id"]
        assertNotNull(id)
        assertNotNull(UUID.fromString(id))

        val hostile = client.get("/v1/meta") { header("X-Request-Id", "<script>alert(1)</script>") }
        assertNotEquals("<script>alert(1)</script>", hostile.headers["X-Request-Id"])
        assertNotNull(UUID.fromString(hostile.headers["X-Request-Id"]))
        val tooLong = client.get("/v1/meta") { header("X-Request-Id", "a".repeat(65)) }
        assertNotNull(UUID.fromString(tooLong.headers["X-Request-Id"]))
    }

    @Test
    fun `every response carries the security headers`() = app {
        for (path in listOf("/v1/meta", "/health/live", "/v1/nothing")) {
            val r = client.get(path)
            assertEquals("nosniff", r.headers["X-Content-Type-Options"], path)
            assertEquals("no-store", r.headers["Cache-Control"], path)
            assertEquals("no-referrer", r.headers["Referrer-Policy"], path)
            assertNull(r.headers["Strict-Transport-Security"], "no HSTS off TLS: a local device would pin it")
            assertEquals("cirava", r.headers["Server"], "no framework/version banner")
        }
    }

    @Test
    fun `behind TLS the responses pin HTTPS`() {
        val tls = TestInfra.backend(behindTls = true)
        try {
            TestInfra.app(tls) {
                assertTrue(client.get("/v1/meta").headers["Strict-Transport-Security"]!!.startsWith("max-age=31536000"))
            }
        } finally {
            tls.close()
        }
    }
}
