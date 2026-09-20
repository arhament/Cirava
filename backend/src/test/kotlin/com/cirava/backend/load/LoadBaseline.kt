package com.cirava.backend.load

import com.cirava.backend.installBackend
import com.cirava.backend.notifications.LocalSinkEmailProvider
import com.cirava.backend.testing.IdentityClient
import com.cirava.backend.testing.IdentityClient.parse
import com.cirava.backend.testing.TestInfra
import com.cirava.contract.v1.CircleMutationResponse
import com.cirava.contract.v1.CreateCircleRequest
import com.cirava.contract.v1.EmailCodeStartRequest
import com.cirava.contract.v1.EmailCodeStartResponse
import com.cirava.contract.v1.EmailCodeVerifyRequest
import com.cirava.contract.v1.PushTokenRequest
import com.cirava.contract.v1.RefreshRequest
import com.cirava.contract.v1.RenameCircleRequest
import com.cirava.contract.v1.SessionGrant
import com.cirava.contract.v1.SignInResponse
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.io.File
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.LongAdder
import kotlin.random.Random

/**
 * The load baseline of Phase 11 (docs/ROADMAP.md §3, "prove capacity with load tests"):
 * the real Netty engine, the real plugin and route graph, real PostGIS and Redis in
 * containers, hit by virtual users that each sign in and then run a read-heavy mix of
 * what a phone does — with `behindTls` on, so every user carries its own forwarded
 * address through the rate limiters exactly as behind the platform's proxy. Not run
 * with the unit suite (`./gradlew :backend:loadBaseline`); the gate is zero failed
 * requests, and the latencies are recorded in docs/ops/load-baseline.md as the number
 * a later change is compared against, never a claim about the hosted environment.
 *
 * Knobs: -Dcirava.load.vus (default 50), -Dcirava.load.seconds (60), -Dcirava.load.thinkMillis (50).
 */
@Tag("load")
class LoadBaseline {
    private val vus = System.getProperty("cirava.load.vus", "50").toInt()
    private val seconds = System.getProperty("cirava.load.seconds", "60").toLong()
    private val thinkMillis = System.getProperty("cirava.load.thinkMillis", "50").toLong()
    private val json = IdentityClient.json

    private class Stats {
        val count = LongAdder()
        val failed = LongAdder()
        val nanos: MutableList<Long> = java.util.Collections.synchronizedList(ArrayList(200_000))
        fun record(elapsed: Long, ok: Boolean) { count.increment(); if (!ok) failed.increment(); nanos += elapsed }
        fun p(q: Double): Double { val s = synchronized(nanos) { nanos.sorted() }; if (s.isEmpty()) return 0.0; return s[((s.size - 1) * q).toInt()] / 1e6 }
        fun max(): Double = (synchronized(nanos) { nanos.maxOrNull() } ?: 0L) / 1e6
    }

    private val stats = ConcurrentHashMap<String, Stats>()
    private fun stat(op: String) = stats.getOrPut(op) { Stats() }

    private class User(val index: Int, var grant: SessionGrant, val circleId: String) {
        val address = "10." + (index / 256 % 256) + "." + (index % 256) + ".7"
        val device = IdentityClient.device("load-device-$index", "Load phone $index")
    }

    private fun HttpRequestBuilder.asUser(u: User) {
        header("X-Forwarded-For", u.address)
        header(HttpHeaders.Authorization, IdentityClient.bearer(u.grant))
    }

    /** Every unexpected answer, counted by status, with the first body kept so a failure explains itself. */
    private val failures = ConcurrentHashMap<String, LongAdder>()
    private val samples = ConcurrentHashMap<String, String>()

    private suspend fun timed(op: String, expect: Int, call: suspend () -> HttpResponse): HttpResponse? {
        val t0 = System.nanoTime()
        val r = try { call() } catch (e: Exception) {
            stat(op).record(System.nanoTime() - t0, false)
            failures.getOrPut("$op -> " + e::class.simpleName) { LongAdder() }.increment()
            return null
        }
        // The body is part of the response time, and an unread body pins the connection so the
        // client cannot reuse it — on Windows that exhausts ephemeral ports within a minute.
        val body = r.bodyAsText()
        val ok = r.status.value == expect
        stat(op).record(System.nanoTime() - t0, ok)
        if (!ok) {
            val key = "$op -> " + r.status.value
            failures.getOrPut(key) { LongAdder() }.increment()
            samples.putIfAbsent(key, body.take(300))
        }
        return r
    }

    private fun ms(v: Double) = "%.1f".format(v)

    @Test
    fun `mixed read-heavy traffic completes with zero failed requests`() = runBlocking<Unit> {
        val sink = LocalSinkEmailProvider(capacity = vus * 2 + 16)
        val backend = TestInfra.backend(outboxEnabled = true, behindTls = true, email = sink)
        TestInfra.clear(backend.db)
        val server = embeddedServer(Netty, port = 0, host = "127.0.0.1") { installBackend(backend, backend.pushFanOut) }.start(wait = false)
        val port = server.engine.resolvedConnectors().first().port
        // OkHttp, as on the phone: it reuses keep-alive connections (Ktor's CIO client opened one socket per
        // request here and exhausted Windows' ephemeral ports within a minute).
        val client = HttpClient(OkHttp) { expectSuccess = false; engine { config { dispatcher(okhttp3.Dispatcher().apply { maxRequests = vus * 2; maxRequestsPerHost = vus * 2 }) } } }
        val base = "http://127.0.0.1:$port"
        try {
            // Every user signs in once (the sign-in itself is measured) and owns one circle.
            val users = (0 until vus).map { i ->
                async(Dispatchers.IO) {
                    val address = "10." + (i / 256 % 256) + "." + (i % 256) + ".7"
                    val device = IdentityClient.device("load-device-$i", "Load phone $i")
                    val email = "load-$i@example.com"
                    val started = timed("POST /v1/auth/email/start", 202) {
                        client.post("$base/v1/auth/email/start") { header("X-Forwarded-For", address); contentType(ContentType.Application.Json); setBody(json.encodeToString(EmailCodeStartRequest.serializer(), EmailCodeStartRequest(email, device))) }
                    }!!
                    val challengeId = started.parse(EmailCodeStartResponse.serializer()).challengeId
                    val verified = timed("POST /v1/auth/email/verify", 200) {
                        client.post("$base/v1/auth/email/verify") { header("X-Forwarded-For", address); contentType(ContentType.Application.Json); setBody(json.encodeToString(EmailCodeVerifyRequest.serializer(), EmailCodeVerifyRequest(challengeId, IdentityClient.lastCode(sink, email), device))) }
                    }!!
                    val grant = verified.parse(SignInResponse.serializer()).session
                    val u = User(i, grant, "")
                    val created = timed("POST /v1/circles", 201) {
                        client.post("$base/v1/circles") { asUser(u); header("Idempotency-Key", UUID.randomUUID().toString()); contentType(ContentType.Application.Json); setBody(json.encodeToString(CreateCircleRequest.serializer(), CreateCircleRequest("Load $i", "Permanent"))) }
                    }!!
                    User(i, grant, created.parse(CircleMutationResponse.serializer()).view.circle.circleId)
                }
            }.awaitAll()

            val deadline = Instant.now().plusSeconds(seconds)
            val wall0 = System.nanoTime()
            users.map { u ->
                async(Dispatchers.IO) {
                    val rnd = Random(u.index)
                    while (Instant.now().isBefore(deadline)) {
                        val roll = rnd.nextInt(100)
                        when {
                            roll < 45 -> timed("GET /v1/circles", 200) { client.get("$base/v1/circles") { asUser(u) } }
                            roll < 70 -> timed("GET /v1/circles/{id}", 200) { client.get("$base/v1/circles/" + u.circleId) { asUser(u) } }
                            roll < 85 -> timed("GET /v1/account", 200) { client.get("$base/v1/account") { asUser(u) } }
                            roll < 90 -> timed("GET /v1/sessions", 200) { client.get("$base/v1/sessions") { asUser(u) } }
                            roll < 94 -> timed("POST /v1/circles/{id}/rename", 200) {
                                client.post("$base/v1/circles/" + u.circleId + "/rename") { asUser(u); header("Idempotency-Key", UUID.randomUUID().toString()); contentType(ContentType.Application.Json); setBody(json.encodeToString(RenameCircleRequest.serializer(), RenameCircleRequest("Load " + u.index + " r" + roll))) }
                            }
                            roll < 97 -> {
                                val r = timed("POST /v1/auth/refresh", 200) {
                                    client.post("$base/v1/auth/refresh") { header("X-Forwarded-For", u.address); contentType(ContentType.Application.Json); setBody(json.encodeToString(RefreshRequest.serializer(), RefreshRequest(u.grant.refreshToken, u.device.deviceId))) }
                                }
                                if (r != null && r.status.value == 200) u.grant = r.parse(com.cirava.contract.v1.RefreshResponse.serializer()).session
                            }
                            else -> timed("PUT /v1/push/token", 204) {
                                client.put("$base/v1/push/token") { asUser(u); contentType(ContentType.Application.Json); setBody(json.encodeToString(PushTokenRequest.serializer(), PushTokenRequest("fcm", "load-token-" + u.index))) }
                            }
                        }
                        if (thinkMillis > 0) delay(thinkMillis)
                    }
                }
            }.awaitAll()
            val wallSeconds = (System.nanoTime() - wall0) / 1e9

            val total = stats.values.sumOf { it.count.sum() }
            val failed = stats.values.sumOf { it.failed.sum() }
            val report = buildString {
                appendLine("# Load baseline — backend")
                appendLine()
                appendLine("Generated by `./gradlew :backend:loadBaseline` on " + Instant.now() + " (`backend/src/test/.../load/LoadBaseline.kt`).")
                appendLine("Real Netty engine over Testcontainers PostGIS + Redis on the developer machine — a regression")
                appendLine("baseline for this code, not a statement about the hosted environment.")
                appendLine()
                appendLine("- Virtual users: $vus, each signed in with its own forwarded address (`behindTls=true`), one circle each")
                appendLine("- Steady state: ${seconds}s, think time $thinkMillis ms between requests, outbox loop on, connection pool 8")
                appendLine("- Machine: " + Runtime.getRuntime().availableProcessors() + " CPUs, JVM " + System.getProperty("java.version") + ", " + System.getProperty("os.name"))
                appendLine("- Total requests: $total (" + "%.0f".format(total / wallSeconds) + " req/s over the steady state), failed: $failed")
                appendLine()
                appendLine("| Operation | Requests | Failed | p50 ms | p90 ms | p95 ms | p99 ms | max ms |")
                appendLine("|---|---:|---:|---:|---:|---:|---:|---:|")
                stats.entries.sortedByDescending { it.value.count.sum() }.forEach { (op, s) ->
                    appendLine("| `$op` | " + s.count.sum() + " | " + s.failed.sum() + " | " + ms(s.p(0.5)) + " | " + ms(s.p(0.9)) + " | " + ms(s.p(0.95)) + " | " + ms(s.p(0.99)) + " | " + ms(s.max()) + " |")
                }
                appendLine()
                if (failures.isNotEmpty()) {
                    appendLine("Failures by status (first body kept):")
                    failures.entries.sortedByDescending { it.value.sum() }.forEach { (k, v) -> appendLine("- `$k` ×" + v.sum() + ": " + (samples[k] ?: "")) }
                    appendLine()
                }
                appendLine("Gate: zero failed requests (a status other than the expected one, or a transport error).")
                appendLine("The latencies are what a later change is compared against on the same machine.")
            }
            println(report)
            val out = File(System.getProperty("cirava.load.report", "build/reports/load-baseline.md"))
            out.parentFile.mkdirs()
            out.writeText(report)
            assertTrue(total > vus * 10, "the run produced too few requests to mean anything: $total")
            assertEquals(0L, failed, "failed requests:\n$report")
        } finally {
            client.close()
            withContext(Dispatchers.IO) { server.stop(1_000, 3_000) }
            backend.close()
        }
    }
}
