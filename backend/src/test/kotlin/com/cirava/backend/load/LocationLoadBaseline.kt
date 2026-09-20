package com.cirava.backend.load

import com.cirava.backend.installBackend
import com.cirava.backend.notifications.LocalSinkEmailProvider
import com.cirava.backend.testing.IdentityClient
import com.cirava.backend.testing.IdentityClient.parse
import com.cirava.backend.testing.TestInfra
import com.cirava.contract.v1.CircleMutationResponse
import com.cirava.contract.v1.CreateCircleRequest
import com.cirava.contract.v1.CreateInvitationRequest
import com.cirava.contract.v1.CreateInvitationResponse
import com.cirava.contract.v1.CreateLocationGrantRequest
import com.cirava.contract.v1.EmailCodeStartRequest
import com.cirava.contract.v1.EmailCodeStartResponse
import com.cirava.contract.v1.EmailCodeVerifyRequest
import com.cirava.contract.v1.InvitationTokenRequest
import com.cirava.contract.v1.LocationPointDto
import com.cirava.contract.v1.PublishLocationRequest
import com.cirava.contract.v1.RealtimeClientFrame
import com.cirava.contract.v1.RealtimeServerFrame
import com.cirava.contract.v1.SessionGrant
import com.cirava.contract.v1.SignInResponse
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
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
 * The location load baseline (docs/adr/0038, plan §140–141): families of four on the
 * real engine — every member publishing under a mix of stationary, walking and driving
 * cadences, every member polling the family's snapshot, and half of them holding a
 * WebSocket that must receive every point their family publishes. Measures publish
 * and snapshot latency, realtime delivery count and fan-out latency (publish accepted →
 * frame received), with zero failed requests as the gate. `./gradlew :backend:locationLoadBaseline`.
 *
 * Knobs: -Dcirava.load.families (12), -Dcirava.load.seconds (60).
 */
@Tag("load")
class LocationLoadBaseline {
    private val families = System.getProperty("cirava.load.families", "12").toInt()
    private val seconds = System.getProperty("cirava.load.seconds", "60").toLong()
    private val json = IdentityClient.json
    private val frames = Json { ignoreUnknownKeys = true; classDiscriminator = "type" }

    private class Stats {
        val count = LongAdder(); val failed = LongAdder()
        val nanos: MutableList<Long> = java.util.Collections.synchronizedList(ArrayList(100_000))
        fun record(elapsed: Long, ok: Boolean) { count.increment(); if (!ok) failed.increment(); nanos += elapsed }
        fun p(q: Double): Double { val s = synchronized(nanos) { nanos.sorted() }; if (s.isEmpty()) return 0.0; return s[((s.size - 1) * q).toInt()] / 1e6 }
    }
    private val stats = ConcurrentHashMap<String, Stats>()
    private fun stat(op: String) = stats.getOrPut(op) { Stats() }
    private val failures = ConcurrentHashMap<String, LongAdder>()

    private class Member(val index: Int, val grant: SessionGrant, val circleId: String, val address: String, val movement: String)
    private val sentAt = ConcurrentHashMap<String, Long>() // "account:seq" -> nanoTime when the publish was sent (removed if not accepted)

    private fun HttpRequestBuilder.asUser(m: Member) { header("X-Forwarded-For", m.address); header(HttpHeaders.Authorization, IdentityClient.bearer(m.grant)) }

    private suspend fun timed(op: String, expect: Int, call: suspend () -> HttpResponse): HttpResponse? {
        val t0 = System.nanoTime()
        val r = try { call() } catch (e: Exception) { stat(op).record(System.nanoTime() - t0, false); failures.getOrPut("$op -> " + e::class.simpleName) { LongAdder() }.increment(); return null }
        r.bodyAsText()
        val ok = r.status.value == expect
        stat(op).record(System.nanoTime() - t0, ok)
        if (!ok) failures.getOrPut("$op -> " + r.status.value) { LongAdder() }.increment()
        return r
    }

    @Test
    fun `families publish, poll and stream with zero failed requests`() = runBlocking<Unit> {
        val sink = LocalSinkEmailProvider(capacity = families * 8 + 16)
        // The server must run on the wall clock: captures are validated against it (+-60 s, 24 h), and a rejected point is a 200.
        val backend = TestInfra.backend(clock = com.cirava.backend.testing.MutableClock().apply { followSystem() }, outboxEnabled = true, behindTls = true, email = sink)
        TestInfra.clear(backend.db)
        val server = embeddedServer(Netty, port = 0, host = "127.0.0.1") { installBackend(backend, backend.pushFanOut) }.start(wait = false)
        val port = server.engine.resolvedConnectors().first().port
        val client = HttpClient(OkHttp) { expectSuccess = false; install(WebSockets); engine { config { dispatcher(okhttp3.Dispatcher().apply { maxRequests = families * 8; maxRequestsPerHost = families * 8 }) } } }
        val base = "http://127.0.0.1:$port"
        try {
            // Build the families: sign in four members each, one circle, everyone shares with everyone.
            val members = (0 until families).map { f ->
                async(Dispatchers.IO) {
                    val people = (0 until 4).map { i ->
                        val index = f * 4 + i
                        val address = "10." + (index / 256 % 256) + "." + (index % 256) + ".9"
                        val device = IdentityClient.device("load-loc-$index", "Load phone $index")
                        val email = "loadloc-$index@example.com"
                        val started = client.post("$base/v1/auth/email/start") { header("X-Forwarded-For", address); contentType(ContentType.Application.Json); setBody(json.encodeToString(EmailCodeStartRequest.serializer(), EmailCodeStartRequest(email, device))) }.parse(EmailCodeStartResponse.serializer())
                        val grant = client.post("$base/v1/auth/email/verify") { header("X-Forwarded-For", address); contentType(ContentType.Application.Json); setBody(json.encodeToString(EmailCodeVerifyRequest.serializer(), EmailCodeVerifyRequest(started.challengeId, IdentityClient.lastCode(sink, email), device))) }.parse(SignInResponse.serializer()).session
                        Triple(index, grant, address)
                    }
                    val (i0, owner, a0) = people[0]
                    val circle = client.post("$base/v1/circles") { header("X-Forwarded-For", a0); header(HttpHeaders.Authorization, IdentityClient.bearer(owner)); header("Idempotency-Key", UUID.randomUUID().toString()); contentType(ContentType.Application.Json); setBody(json.encodeToString(CreateCircleRequest.serializer(), CreateCircleRequest("Family $f", "Permanent"))) }.parse(CircleMutationResponse.serializer()).view.circle.circleId
                    for ((_, g, a) in people.drop(1)) {
                        val inv = client.post("$base/v1/circles/$circle/invitations") { header("X-Forwarded-For", a0); header(HttpHeaders.Authorization, IdentityClient.bearer(owner)); header("Idempotency-Key", UUID.randomUUID().toString()); contentType(ContentType.Application.Json); setBody(json.encodeToString(CreateInvitationRequest.serializer(), CreateInvitationRequest(g.accountId))) }.parse(CreateInvitationResponse.serializer())
                        val accepted = client.post("$base/v1/invitations/accept") { header("X-Forwarded-For", a); header(HttpHeaders.Authorization, IdentityClient.bearer(g)); header("Idempotency-Key", UUID.randomUUID().toString()); contentType(ContentType.Application.Json); setBody(json.encodeToString(InvitationTokenRequest.serializer(), InvitationTokenRequest(inv.token))) }
                        assertEquals(200, accepted.status.value, accepted.bodyAsText())
                    }
                    val ms = people.mapIndexed { i, (index, g, a) -> Member(index, g, circle, a, listOf("stationary", "walking", "driving", "stationary")[i]) }
                    for (from in ms) for (to in ms) if (from !== to) {
                        val r = timed("POST /v1/circles/{id}/location-grants", 201) { client.post("$base/v1/circles/$circle/location-grants") { asUser(from); contentType(ContentType.Application.Json); setBody(json.encodeToString(CreateLocationGrantRequest.serializer(), CreateLocationGrantRequest(to.grant.accountId))) } }
                        requireNotNull(r)
                    }
                    ms
                }
            }.awaitAll().flatten()

            // Half the members hold a stream and count what they receive; fan-out latency is measured from the publish's acceptance.
            val received = LongAdder()
            val otherFrames = ConcurrentHashMap<String, LongAdder>()
            val fanoutNanos: MutableList<Long> = java.util.Collections.synchronizedList(ArrayList())
            val streamers = members.filter { it.index % 2 == 0 }
            val outer = this
            val sessions = streamers.map { m ->
                async(Dispatchers.IO) {
                    val s = client.webSocketSession("ws://127.0.0.1:$port/v1/realtime") { header("X-Forwarded-For", m.address) }
                    s.send(Frame.Text(frames.encodeToString(RealtimeClientFrame.serializer(), RealtimeClientFrame.Auth(m.grant.accessToken))))
                    s.send(Frame.Text(frames.encodeToString(RealtimeClientFrame.serializer(), RealtimeClientFrame.Subscribe(m.circleId))))
                    // The reader must not be a child of this async, or awaitAll would wait for the stream to end.
                    outer.launch(Dispatchers.IO) {
                        try {
                            for (frame in s.incoming) {
                                val f = runCatching { frames.decodeFromString(RealtimeServerFrame.serializer(), (frame as Frame.Text).readText()) }.getOrNull() ?: continue
                                otherFrames.getOrPut(f::class.simpleName ?: "?") { LongAdder() }.increment()
                                if (f is RealtimeServerFrame.Location) { received.increment(); sentAt[f.member.accountId + ":" + f.member.deviceSeq]?.let { fanoutNanos += System.nanoTime() - it } }
                            }
                        } catch (_: Exception) { }
                    }
                    s
                }
            }.awaitAll()
            delay(1_000)

            val deadline = Instant.now().plusSeconds(seconds)
            val wall0 = System.nanoTime()
            var publishes = 0L
            members.map { m ->
                async(Dispatchers.IO) {
                    val rnd = Random(m.index)
                    var seq = 0L
                    var lat = 31.5 + m.index * 0.001; var lon = 74.3
                    val cadenceMillis = when (m.movement) { "driving" -> 10_000L; "walking" -> 30_000L; else -> 60_000L }
                    var nextPublish = System.currentTimeMillis() + rnd.nextLong(cadenceMillis)
                    var nextPoll = System.currentTimeMillis() + rnd.nextLong(10_000)
                    while (Instant.now().isBefore(deadline)) {
                        val now = System.currentTimeMillis()
                        if (now >= nextPublish) {
                            seq++
                            if (m.movement == "driving") lat += 0.001 else if (m.movement == "walking") lat += 0.0002
                            val key = m.grant.accountId + ":" + seq
                            val t = System.nanoTime()
                            sentAt[key] = t // before the request: the frame can reach a streamer before this response returns
                            val r = timed("POST /v1/location/publish", 200) { client.post("$base/v1/location/publish") { asUser(m); contentType(ContentType.Application.Json); setBody(json.encodeToString(PublishLocationRequest.serializer(), PublishLocationRequest(listOf(LocationPointDto(seq, lat, lon, Instant.now(), 12f, "Gnss", "Precise", false))))) } }
                            if (r != null && r.status.value == 200) { if (!json.decodeFromString(com.cirava.contract.v1.PublishLocationResponse.serializer(), r.bodyAsText()).accepted.contains(seq)) { sentAt.remove(key); failures.getOrPut("POST /v1/location/publish -> rejected point") { LongAdder() }.increment() } } else sentAt.remove(key)
                            nextPublish = now + cadenceMillis
                        }
                        if (now >= nextPoll) {
                            timed("GET /v1/circles/{id}/locations", 200) { client.get("$base/v1/circles/${m.circleId}/locations") { asUser(m) } }
                            nextPoll = now + 10_000
                        }
                        delay(250)
                    }
                }
            }.awaitAll()
            val wallSeconds = (System.nanoTime() - wall0) / 1e9
            delay(1_000)
            sessions.forEach { runCatching { it.close() } }

            val total = stats.values.sumOf { it.count.sum() }
            // A rejected point inside a 200 is a failed publish for the gate, though not a failed request for the table.
            val failed = stats.values.sumOf { it.failed.sum() } + (failures["POST /v1/location/publish -> rejected point"]?.sum() ?: 0L)
            val expectedFrames = sentAt.keys.sumOf { key -> val account = key.substringBefore(':'); streamers.count { s -> s.grant.accountId != account && members.first { it.grant.accountId == account }.circleId == s.circleId } }.toLong()
            val fan = fanoutNanos.sorted()
            fun fp(q: Double) = if (fan.isEmpty()) 0.0 else fan[((fan.size - 1) * q).toInt()] / 1e6
            val report = buildString {
                appendLine("# Location load baseline — backend")
                appendLine()
                appendLine("Generated by `./gradlew :backend:locationLoadBaseline` on " + Instant.now() + " (`backend/src/test/.../load/LocationLoadBaseline.kt`).")
                appendLine("Real Netty engine over Testcontainers PostGIS + Redis on the developer machine — a regression baseline, not a claim about the hosted environment.")
                appendLine()
                appendLine("- Families: $families × 4 members (one stationary at 60 s, one walking at 30 s, one driving at 10 s, one stationary), everyone sharing with everyone in the family")
                appendLine("- Every member polls the family snapshot every 10 s; every second member holds a WebSocket subscribed to the family; steady state ${seconds}s")
                appendLine("- Machine: " + Runtime.getRuntime().availableProcessors() + " CPUs, JVM " + System.getProperty("java.version") + ", " + System.getProperty("os.name"))
                appendLine("- Total requests: $total (" + "%.0f".format(total / wallSeconds) + " req/s), failed: $failed")
                appendLine("- Realtime frames delivered: " + received.sum() + " of " + expectedFrames + " expected (" + (if (expectedFrames == 0L) "n/a" else "%.1f%%".format(100.0 * received.sum() / expectedFrames)) + ")")
                appendLine("- Frames by type: " + otherFrames.entries.joinToString { it.key + "=" + it.value.sum() })
                appendLine("- Fan-out latency, publish request sent → frame received at another member: p50 " + "%.1f".format(fp(0.5)) + " ms, p95 " + "%.1f".format(fp(0.95)) + " ms, p99 " + "%.1f".format(fp(0.99)) + " ms")
                appendLine()
                appendLine("| Operation | Requests | Failed | p50 ms | p90 ms | p95 ms | p99 ms |")
                appendLine("|---|---:|---:|---:|---:|---:|---:|")
                stats.entries.sortedByDescending { it.value.count.sum() }.forEach { (op, s) ->
                    appendLine("| `$op` | " + s.count.sum() + " | " + s.failed.sum() + " | " + "%.1f".format(s.p(0.5)) + " | " + "%.1f".format(s.p(0.9)) + " | " + "%.1f".format(s.p(0.95)) + " | " + "%.1f".format(s.p(0.99)) + " |")
                }
                if (failures.isNotEmpty()) { appendLine(); appendLine("Failures: " + failures.entries.joinToString { it.key + " ×" + it.value.sum() }) }
                appendLine()
                appendLine("Gate: zero failed requests and at least 99 % of expected realtime frames delivered.")
            }
            println(report)
            val out = File(System.getProperty("cirava.load.report", "build/reports/location-load-baseline.md"))
            out.parentFile.mkdirs(); out.writeText(report)
            assertEquals(0L, failed, "failed requests:\n$report")
            assertTrue(expectedFrames > 0 && received.sum() >= expectedFrames * 99 / 100, "realtime delivery below 99 %:\n$report")
        } finally {
            client.close()
            withContext(Dispatchers.IO) { server.stop(1_000, 3_000) }
            backend.close()
        }
    }
}
