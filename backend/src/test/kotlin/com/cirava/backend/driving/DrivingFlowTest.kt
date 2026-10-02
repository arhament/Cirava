package com.cirava.backend.driving

import com.cirava.backend.Backend
import com.cirava.backend.notifications.LocalSinkEmailProvider
import com.cirava.backend.testing.IdentityClient
import com.cirava.backend.testing.IdentityClient.auth
import com.cirava.backend.testing.IdentityClient.errorReason
import com.cirava.backend.testing.IdentityClient.parse
import com.cirava.backend.testing.MutableClock
import com.cirava.backend.testing.TestInfra
import com.cirava.contract.v1.DrivingInsightsDto
import com.cirava.contract.v1.DrivingLimits
import com.cirava.contract.v1.DrivingReasons
import com.cirava.contract.v1.DrivingSummariesResponse
import com.cirava.contract.v1.DrivingSummaryDto
import com.cirava.contract.v1.PublishDrivingSummaryRequest
import com.cirava.contract.v1.SessionGrant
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
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Driving summaries on the server (docs/adr/0046): what a drive was, never where it went.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DrivingFlowTest {
    private val clock = MutableClock()
    private val sink = LocalSinkEmailProvider()
    private val backend: Backend = TestInfra.backend(clock, email = sink)
    private val json = IdentityClient.json

    @BeforeEach
    fun clean() {
        runBlocking { TestInfra.clear(backend.db) }
        sink.clear()
    }

    @AfterAll
    fun close() = backend.close()

    private fun summary(
        id: String = UUID.randomUUID().toString(),
        startedAt: Instant = clock.instant().minusSeconds(3600),
        minutes: Long = 30,
        metres: Int? = 12_000,
        certainty: String = "High",
        tripId: String? = null,
        durationSeconds: Long? = null
    ) = DrivingSummaryDto(
        summaryId = id,
        // Ignored by the server, which uses the token's account: a client cannot file a drive against
        // somebody else by filling this in.
        accountId = UUID.randomUUID().toString(),
        startedAt = startedAt,
        endedAt = startedAt.plusSeconds(minutes * 60),
        durationSeconds = durationSeconds ?: (minutes * 60),
        distanceMeters = metres,
        certainty = certainty,
        tripId = tripId
    )

    private suspend fun publish(client: HttpClient, grant: SessionGrant, vararg summaries: DrivingSummaryDto): HttpResponse =
        client.post("/v1/driving/summaries") {
            auth(grant); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(PublishDrivingSummaryRequest.serializer(), PublishDrivingSummaryRequest(summaries.toList())))
        }

    private suspend fun history(client: HttpClient, grant: SessionGrant, limit: Int? = null): List<DrivingSummaryDto> =
        client.get("/v1/driving/summaries" + (limit?.let { "?limit=$it" } ?: "")) { auth(grant) }
            .parse(DrivingSummariesResponse.serializer()).summaries

    // ---- identity and idempotency ----------------------------------------------------------------

    @Test
    fun `a drive is stored once, and a retried upload is the same drive answered 200`() = TestInfra.app(backend) {
        val grant = IdentityClient.signIn(client, sink, "drive@example.com").session
        val one = summary()

        val created = publish(client, grant, one)
        assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
        // A phone draining a queue after a tunnel must not double-count a journey. 200 rather than
        // 201 is the same distinction messaging makes for a resent message.
        assertEquals(HttpStatusCode.OK, publish(client, grant, one).status)
        assertEquals(1, history(client, grant).size)
    }

    @Test
    fun `the drive is filed against the token's account, not the one the body claims`() = TestInfra.app(backend) {
        val mine = IdentityClient.signIn(client, sink, "mine@example.com").session
        val theirs = IdentityClient.signIn(client, sink, "theirs@example.com").session
        publish(client, mine, summary())
        // The body's accountId was a random id. If it were trusted, this drive would be somewhere else.
        assertEquals(1, history(client, mine).size)
        assertTrue(history(client, theirs).isEmpty())
    }

    @Test
    fun `one person's drives are invisible to another, because no grant exists that could share them`() = TestInfra.app(backend) {
        // The finding behind the self-scoped design: DrivingShareGrant has no server table, so there is
        // no route that takes an account id and no way to authorize one. Sharing driving history needs
        // a consent model nobody has designed (docs/adr/0046).
        val mine = IdentityClient.signIn(client, sink, "mine@example.com").session
        publish(client, mine, summary(), summary())
        val theirs = IdentityClient.signIn(client, sink, "theirs@example.com").session
        assertEquals(2, history(client, mine).size)
        assertTrue(history(client, theirs).isEmpty())
    }

    @Test
    fun `an unauthenticated caller gets nothing`() = TestInfra.app(backend) {
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/driving/summaries").status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/driving/insights").status)
    }

    // ---- validation ------------------------------------------------------------------------------

    @Test
    fun `a drive that ends before it starts, or is observed for longer than it lasted, is refused`() = TestInfra.app(backend) {
        val grant = IdentityClient.signIn(client, sink, "bad@example.com").session
        val backwards = summary(minutes = -30)
        assertEquals(HttpStatusCode.BadRequest, publish(client, grant, backwards).status)

        // Observed longer than it lasted: a clock the server has no reason to believe. Refused rather
        // than clamped — storing a repaired version of a phone's claim hides the bug from whoever has
        // to fix it.
        val impossible = summary(minutes = 10, durationSeconds = 3600)
        val r = publish(client, grant, impossible)
        assertEquals(HttpStatusCode.BadRequest, r.status)
        assertEquals(DrivingReasons.MALFORMED, r.errorReason())
        assertTrue(history(client, grant).isEmpty())
    }

    @Test
    fun `a certainty outside the vocabulary is refused, and so is a negative distance`() = TestInfra.app(backend) {
        val grant = IdentityClient.signIn(client, sink, "bad@example.com").session
        assertEquals(HttpStatusCode.BadRequest, publish(client, grant, summary(certainty = "Certain")).status)
        assertEquals(HttpStatusCode.BadRequest, publish(client, grant, summary(metres = -1)).status)
    }

    @Test
    fun `a drive that ends in the future is refused`() = TestInfra.app(backend) {
        val grant = IdentityClient.signIn(client, sink, "future@example.com").session
        val ahead = summary(startedAt = clock.instant().plusSeconds(3600))
        assertEquals(HttpStatusCode.BadRequest, publish(client, grant, ahead).status)
    }

    @Test
    fun `a batch past the maximum is refused whole, rather than half-stored`() = TestInfra.app(backend) {
        val grant = IdentityClient.signIn(client, sink, "many@example.com").session
        val many = Array(DrivingLimits.MAX_SUMMARIES_PER_UPLOAD + 1) { summary() }
        val r = publish(client, grant, *many)
        assertEquals(HttpStatusCode.BadRequest, r.status)
        assertEquals(DrivingReasons.TOO_MANY, r.errorReason())
        assertTrue(history(client, grant).isEmpty())
    }

    @Test
    fun `one bad drive in a batch rejects the batch, so a client cannot be left guessing what landed`() = TestInfra.app(backend) {
        val grant = IdentityClient.signIn(client, sink, "mixed@example.com").session
        assertEquals(HttpStatusCode.BadRequest, publish(client, grant, summary(), summary(certainty = "nonsense")).status)
        assertTrue(history(client, grant).isEmpty(), "a partial batch was stored")
    }

    @Test
    fun `a drive with no measured distance is kept, because null is not zero`() = TestInfra.app(backend) {
        val grant = IdentityClient.signIn(client, sink, "nodist@example.com").session
        assertEquals(HttpStatusCode.Created, publish(client, grant, summary(metres = null)).status)
        // A zero would read as "went nowhere", which is a different claim from "could not measure".
        assertNull(history(client, grant).single().distanceMeters)
    }

    // ---- history and insights --------------------------------------------------------------------

    @Test
    fun `history is newest first and bounded, and a limit past the maximum is clamped`() = TestInfra.app(backend) {
        val grant = IdentityClient.signIn(client, sink, "history@example.com").session
        val base = clock.instant().minusSeconds(10 * 3600)
        repeat(5) { i -> publish(client, grant, summary(startedAt = base.plusSeconds(i * 3600L), minutes = 10)) }

        val all = history(client, grant)
        assertEquals(5, all.size)
        assertEquals(all.map { it.startedAt }.sortedDescending(), all.map { it.startedAt })
        assertEquals(2, history(client, grant, limit = 2).size)
        // Clamped rather than refused: a client asking for too much is answered with what is reasonable.
        assertEquals(5, history(client, grant, limit = DrivingLimits.MAX_HISTORY + 1000).size)
    }

    @Test
    fun `insights are counts and sums of things that happened, and nothing else`() = TestInfra.app(backend) {
        val grant = IdentityClient.signIn(client, sink, "insight@example.com").session
        val base = clock.instant().minusSeconds(6 * 3600)
        publish(client, grant, summary(startedAt = base, minutes = 20, metres = 8_000))
        publish(client, grant, summary(startedAt = base.plusSeconds(3600), minutes = 48, metres = 31_000))
        publish(client, grant, summary(startedAt = base.plusSeconds(7200), minutes = 5, metres = 1_200))

        val insights = client.get("/v1/driving/insights?days=7") { auth(grant) }.parse(DrivingInsightsDto.serializer())
        assertEquals(3, insights.driveCount)
        assertEquals((20 + 48 + 5) * 60L, insights.totalSeconds)
        assertEquals(8_000 + 31_000 + 1_200, insights.totalMeters)
        assertEquals(31_000, insights.longestDriveMeters)
        assertEquals(48 * 60L, insights.longestDriveSeconds)
        // "You drove for 48 minutes" and "your longest drive was 31 km" are the only shapes of
        // statement this supports. There is no score field to be tempted by.
        assertFalse(
            insights.toString().contains(Regex("score|rating|risk|safe|aggressive", RegexOption.IGNORE_CASE)),
            "insights carried something that reads as a judgement: $insights"
        )
    }

    @Test
    fun `insights over a window with no drives are zero rather than absent`() = TestInfra.app(backend) {
        val grant = IdentityClient.signIn(client, sink, "empty@example.com").session
        val insights = client.get("/v1/driving/insights?days=7") { auth(grant) }.parse(DrivingInsightsDto.serializer())
        assertEquals(0, insights.driveCount)
        assertEquals(0L, insights.totalSeconds)
        // Null, not zero: no drive in the window measured a distance, which is not the same as having
        // driven zero metres.
        assertNull(insights.totalMeters)
    }

    @Test
    fun `insights count only the window asked for`() = TestInfra.app(backend) {
        val grant = IdentityClient.signIn(client, sink, "window@example.com").session
        publish(client, grant, summary(startedAt = clock.instant().minusSeconds(2 * 3600), minutes = 30))
        publish(client, grant, summary(startedAt = clock.instant().minus(Duration.ofDays(20)), minutes = 30))
        assertEquals(1, client.get("/v1/driving/insights?days=7") { auth(grant) }.parse(DrivingInsightsDto.serializer()).driveCount)
        assertEquals(2, client.get("/v1/driving/insights?days=30") { auth(grant) }.parse(DrivingInsightsDto.serializer()).driveCount)
    }

    // ---- privacy and retention -------------------------------------------------------------------

    @Test
    fun `no coordinate is anywhere on the driving wire, nor any column that could hold one`() = TestInfra.app(backend) {
        val grant = IdentityClient.signIn(client, sink, "privacy@example.com").session
        publish(client, grant, summary())
        val text = client.get("/v1/driving/summaries") { auth(grant) }.bodyAsText()
        // Read as text so a field carrying geometry could not be added without this failing — the same
        // technique SafetyFlowTest uses for the safety wire.
        assertFalse(
            Regex("""-?\d{1,3}\.\d{4,}[^0-9]{1,6}-?\d{1,3}\.\d{4,}""").containsMatchIn(text),
            "the driving wire carried a coordinate-shaped pair: $text"
        )
        listOf("latitude", "longitude", "polyline", "coordinate", "point").forEach {
            assertFalse(text.contains(it, ignoreCase = true), "the driving wire names '$it'")
        }
        val columns = backend.db.read { tx ->
            tx.query(
                """SELECT column_name FROM information_schema.columns WHERE table_name = 'driving_summaries'
                   AND (column_name ILIKE '%lat%' OR column_name ILIKE '%lon%' OR column_name ILIKE '%point%' OR udt_name = 'geography')"""
            ) { it.getString(1) }
        }
        assertTrue(columns.isEmpty(), "driving_summaries has a coordinate column: $columns")
    }

    @Test
    fun `a printed row says how long and how sure, never where`() {
        val row = DrivingSummaryRow(
            UUID.randomUUID(), UUID.randomUUID(), Instant.parse("2026-10-02T08:00:00Z"), Instant.parse("2026-10-02T08:30:00Z"),
            1800, 12_000, "High", null, Instant.parse("2026-10-02T08:30:00Z")
        )
        val text = row.toString()
        assertTrue(text.contains("durationSeconds=1800"), text)
        assertTrue(text.contains("hasDistance=true"), text)
        // Not the distance itself: a sequence of distances is a routine, and a log line is the one
        // place nobody is checking what accumulates.
        assertFalse(text.contains("12000"), text)
    }

    @Test
    fun `a summary is dropped once it has aged out, and a recent one is not`() = TestInfra.app(backend) {
        val grant = IdentityClient.signIn(client, sink, "retention@example.com").session
        val old = summary(startedAt = clock.instant().minus(Duration.ofDays(120)), minutes = 20)
        val recent = summary(startedAt = clock.instant().minus(Duration.ofDays(2)), minutes = 20)
        publish(client, grant, old, recent)
        assertEquals(2, history(client, grant).size)

        backend.driving.runUpkeep(Duration.ofDays(DrivingLimits.RETENTION_DAYS))
        val left = history(client, grant)
        assertEquals(1, left.size)
        assertEquals(recent.summaryId, left.single().summaryId)
    }

    @Test
    fun `deleting the account takes its drives`() = TestInfra.app(backend) {
        val grant = IdentityClient.signIn(client, sink, "gone@example.com").session
        publish(client, grant, summary())
        backend.db.transaction { tx -> tx.execute("DELETE FROM accounts WHERE id = ?", UUID.fromString(grant.accountId)) }
        val left = backend.db.read { tx -> tx.queryOne("SELECT count(*) FROM driving_summaries") { it.getLong(1) } }
        assertEquals(0L, left)
    }
}
