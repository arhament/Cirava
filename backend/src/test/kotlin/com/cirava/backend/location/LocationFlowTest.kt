package com.cirava.backend.location

import com.cirava.backend.Backend
import com.cirava.backend.notifications.LocalSinkEmailProvider
import com.cirava.backend.testing.IdentityClient
import com.cirava.backend.testing.IdentityClient.auth
import com.cirava.backend.testing.IdentityClient.errorReason
import com.cirava.backend.testing.IdentityClient.parse
import com.cirava.backend.testing.MutableClock
import com.cirava.backend.testing.TestInfra
import com.cirava.contract.v1.CircleLocationsResponse
import com.cirava.contract.v1.CircleMutationResponse
import com.cirava.contract.v1.CreateCircleRequest
import com.cirava.contract.v1.CreateInvitationRequest
import com.cirava.contract.v1.CreateInvitationResponse
import com.cirava.contract.v1.CreateLocationGrantRequest
import com.cirava.contract.v1.InvitationTokenRequest
import com.cirava.contract.v1.LocationGrantDto
import com.cirava.contract.v1.LocationPointDto
import com.cirava.contract.v1.LocationVisibilityResponse
import com.cirava.contract.v1.MemberHistoryResponse
import com.cirava.contract.v1.PublishLocationRequest
import com.cirava.contract.v1.PublishLocationResponse
import com.cirava.contract.v1.SessionGrant
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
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
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.KSerializer
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.time.Instant
import java.util.UUID

/**
 * The location cloud over HTTP against real PostGIS (docs/adr/0038): consent is a row
 * the evaluator reads, a point is published only by its owner and accepted only if it
 * is newer, a retry is not a duplicate, the snapshot shows exactly what the caller
 * may see, revocation and membership changes end visibility on the next read, and
 * nothing is ever answered by account id.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LocationFlowTest {
    private val clock = MutableClock()
    private val sink = LocalSinkEmailProvider()
    private val backend: Backend = TestInfra.backend(clock, email = sink)
    private val json = IdentityClient.json

    @BeforeEach
    fun clean() { runBlocking { TestInfra.clear(backend.db) }; sink.clear() }

    @AfterAll
    fun close() = backend.close()

    private fun HttpRequestBuilder.idempotent() = header("Idempotency-Key", UUID.randomUUID().toString())

    private suspend fun <T> HttpClient.mutate(path: String, grant: SessionGrant, serializer: KSerializer<T>? = null, body: T? = null): HttpResponse =
        post(path) { auth(grant); idempotent(); contentType(ContentType.Application.Json); setBody(if (serializer != null && body != null) json.encodeToString(serializer, body) else "{}") }

    private suspend fun signIn(client: HttpClient, name: String) = IdentityClient.signIn(client, sink, "$name@example.com", IdentityClient.device("device-test-$name-1", name)).session

    /** Ana owns a circle; Ben and Cy are active members of it. */
    private suspend fun HttpClient.family(ana: SessionGrant, vararg others: SessionGrant): String {
        val circle = mutate("/v1/circles", ana, CreateCircleRequest.serializer(), CreateCircleRequest("Family", "Permanent")).parse(CircleMutationResponse.serializer()).view.circle.circleId
        for (other in others) {
            val inv = mutate("/v1/circles/$circle/invitations", ana, CreateInvitationRequest.serializer(), CreateInvitationRequest(other.accountId)).parse(CreateInvitationResponse.serializer())
            val accepted = mutate("/v1/invitations/accept", other, InvitationTokenRequest.serializer(), InvitationTokenRequest(inv.token))
            assertEquals(HttpStatusCode.OK, accepted.status, accepted.bodyAsText())
        }
        return circle
    }

    private suspend fun HttpClient.share(granter: SessionGrant, circle: String, recipient: SessionGrant, validFor: Long? = null): HttpResponse =
        post("/v1/circles/$circle/location-grants") { auth(granter); contentType(ContentType.Application.Json); setBody(json.encodeToString(CreateLocationGrantRequest.serializer(), CreateLocationGrantRequest(recipient.accountId, validFor))) }

    private fun point(seq: Long, at: Instant, lat: Double = 31.5204, lon: Double = 74.3587, accuracy: Float? = 12f, precision: String = "Precise", mocked: Boolean = false) =
        LocationPointDto(seq, lat, lon, at, accuracy, "Gnss", precision, mocked)

    private suspend fun HttpClient.publish(grant: SessionGrant, vararg points: LocationPointDto): PublishLocationResponse {
        val r = post("/v1/location/publish") { auth(grant); contentType(ContentType.Application.Json); setBody(json.encodeToString(PublishLocationRequest.serializer(), PublishLocationRequest(points.toList()))) }
        assertEquals(HttpStatusCode.OK, r.status, r.bodyAsText())
        return r.parse(PublishLocationResponse.serializer())
    }

    private suspend fun HttpClient.locations(grant: SessionGrant, circle: String): CircleLocationsResponse {
        val r = get("/v1/circles/$circle/locations") { auth(grant) }
        assertEquals(HttpStatusCode.OK, r.status, r.bodyAsText())
        return r.parse(CircleLocationsResponse.serializer())
    }

    @Test
    fun `consent decides - a grant opens exactly one pair in one circle, and only the granter can end it`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben"); val cy = signIn(client, "cy")
        val circle = client.family(ana, ben, cy)
        client.publish(ana, point(1, clock.instant().minusSeconds(5)))

        // Nobody sees Ana yet: membership is not consent. She appears as "NotShared" to both.
        val before = client.locations(ben, circle)
        assertTrue(before.visible.none { it.accountId == ana.accountId })
        assertEquals("NotShared", before.unavailable.single { it.accountId == ana.accountId }.reason)

        val granted = client.share(ana, circle, ben)
        assertEquals(HttpStatusCode.Created, granted.status, granted.bodyAsText())
        val grant = granted.parse(LocationGrantDto.serializer())
        assertEquals("Granted", grant.state); assertNull(grant.expiresAt)
        // The same request again is the same grant, not a second one.
        assertEquals(grant.grantId, client.share(ana, circle, ben).parse(LocationGrantDto.serializer()).grantId)

        val benSees = client.locations(ben, circle)
        val anaPoint = benSees.visible.single { it.accountId == ana.accountId }
        assertEquals(1, anaPoint.deviceSeq); assertEquals("Live", anaPoint.freshness); assertEquals("Precise", anaPoint.precision)
        assertTrue(benSees.visible.none { it.accountId == cy.accountId }, "Cy has not shared with Ben")
        assertEquals("NotShared", benSees.unavailable.single { it.accountId == cy.accountId }.reason)
        // Cy still sees nothing of Ana: a grant to somebody else is no grant.
        assertTrue(client.locations(cy, circle).visible.none { it.accountId == ana.accountId })
        // Ben's own point is absent until he publishes; he is not "unavailable" to himself.
        assertTrue(benSees.unavailable.none { it.accountId == ben.accountId })

        // The owner cannot revoke Ben's consent for him; Cy cannot revoke Ana's grant.
        assertEquals(HttpStatusCode.Forbidden, client.delete("/v1/location-grants/${grant.grantId}") { auth(cy) }.status)
        val revoked = client.delete("/v1/location-grants/${grant.grantId}") { auth(ana) }
        assertEquals(HttpStatusCode.OK, revoked.status, revoked.bodyAsText())
        assertEquals("Revoked", revoked.parse(LocationGrantDto.serializer()).state)
        assertTrue(client.locations(ben, circle).visible.none { it.accountId == ana.accountId }, "revocation ends visibility on the next read")
        assertEquals(HttpStatusCode.OK, client.delete("/v1/location-grants/${grant.grantId}") { auth(ana) }.status, "revoking twice is idempotent")

        val visibility = client.get("/v1/location/visibility") { auth(ana) }.parse(LocationVisibilityResponse.serializer())
        assertTrue(visibility.given.isEmpty()); assertNotNull(visibility.latest)
        val bens = client.get("/v1/location/visibility") { auth(ben) }.parse(LocationVisibilityResponse.serializer())
        assertTrue(bens.received.isEmpty() && bens.given.isEmpty() && bens.latest == null)
    }

    @Test
    fun `a temporary grant expires on the server's clock and is refused outside its bounds`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val circle = client.family(ana, ben)
        assertEquals(HttpStatusCode.BadRequest, client.share(ana, circle, ben, validFor = 30).status)
        assertEquals(HttpStatusCode.BadRequest, client.share(ana, circle, ben, validFor = 31L * 86_400).status)
        assertEquals(HttpStatusCode.BadRequest, client.share(ana, circle, ana).status, "nobody shares with themselves")
        val grant = client.share(ana, circle, ben, validFor = 120).parse(LocationGrantDto.serializer())
        assertEquals(clock.instant().plusSeconds(120), grant.expiresAt)
        client.publish(ana, point(1, clock.instant()))
        assertEquals(1, client.locations(ben, circle).visible.size)
        clock.advance(121)
        assertTrue(client.locations(ben, circle).visible.isEmpty(), "expiry is computed at read time, before any worker ran")
        assertEquals(1, backend.locations.expireDue(), "the worker then records the expiry")
        assertEquals(0, backend.locations.expireDue())
    }

    @Test
    fun `a publish is validated against the server's clock, ordered by capture, and a retry is not a duplicate`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val circle = client.family(ana, ben)
        client.share(ana, circle, ben)
        val now = clock.instant()

        val first = client.publish(ana, point(1, now.minusSeconds(60)), point(2, now.minusSeconds(30)), point(3, now.plusSeconds(120)), point(4, now.minusSeconds(90_000)), point(5, now, lat = 95.0), point(6, now, accuracy = 50_000f))
        assertEquals(listOf(1L, 2L), first.accepted)
        assertEquals(mapOf(3L to "FutureCapture", 4L to "TooOld", 5L to "CoordinateOutOfRange", 6L to "AccuracyOutOfRange"), first.rejected.associate { it.deviceSeq to it.reason })
        assertEquals(now.minusSeconds(30), first.latestCapturedAt)

        // An older capture arriving later never moves the person back; the sequence still advances.
        val late = client.publish(ana, point(7, now.minusSeconds(45)))
        assertEquals(listOf(7L), late.accepted)
        assertEquals(now.minusSeconds(30), late.latestCapturedAt)
        assertEquals(2, client.locations(ben, circle).visible.single().deviceSeq)

        // A retried batch is acknowledged and applied nowhere twice.
        val retry = client.publish(ana, point(1, now.minusSeconds(60)), point(2, now.minusSeconds(30)))
        assertEquals(listOf(1L, 2L), retry.accepted)
        val trail = backend.db.read { tx -> LocationStore.historyCount(tx, UUID.fromString(ana.accountId)) }
        assertEquals(1, trail, "the trail keeps points spaced by policy: one within five minutes")
        assertEquals(1, backend.db.read { tx -> tx.queryOne("SELECT count(*) FROM latest_locations") { it.getLong(1) } })

        // Batch bounds and an empty publish are refused as validation, not as a 500.
        assertEquals(HttpStatusCode.BadRequest, client.post("/v1/location/publish") { auth(ana); contentType(ContentType.Application.Json); setBody("""{"points":[]}""") }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.post("/v1/location/publish") { contentType(ContentType.Application.Json); setBody("""{"points":[]}""") }.status)
    }

    @Test
    fun `mocked and approximate points stay marked, and the trail is spaced and bounded`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val circle = client.family(ana, ben)
        client.share(ana, circle, ben)
        val t0 = clock.instant().minusSeconds(1200)
        client.publish(ana, point(1, t0, precision = "Approximate", mocked = true))
        val seen = client.locations(ben, circle).visible.single()
        assertTrue(seen.mocked); assertEquals("Approximate", seen.precision)
        assertEquals("Aging", seen.freshness, "a twenty-minute-old capture is aging whatever the server clock says about receipt")
        // Ten points a minute apart: the trail keeps those five minutes apart.
        client.publish(ana, *(2L..11L).map { point(it, t0.plusSeconds(60 * it)) }.toTypedArray())
        assertEquals(3, backend.db.read { tx -> LocationStore.historyCount(tx, UUID.fromString(ana.accountId)) })
        // Retention: everything older than the policy goes.
        clock.advance(2 * 86_400)
        assertEquals(3, backend.locations.applyRetention())
        assertEquals(0, backend.db.read { tx -> LocationStore.historyCount(tx, UUID.fromString(ana.accountId)) })
    }

    @Test
    fun `leaving, removal and dissolution end visibility without touching the grant, and stopping publishing withdraws the point`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben"); val cy = signIn(client, "cy")
        val circle = client.family(ana, ben, cy)
        client.share(ana, circle, ben); client.share(ana, circle, cy)
        client.publish(ana, point(1, clock.instant()))
        assertEquals(1, client.locations(ben, circle).visible.size)

        assertEquals(HttpStatusCode.OK, client.mutate<Unit>("/v1/circles/$circle/leave", ben).status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/v1/circles/$circle/locations") { auth(ben) }.status, "a former member cannot even ask")

        assertEquals(HttpStatusCode.OK, client.mutate<Unit>("/v1/circles/$circle/members/${cy.accountId}/remove", ana).status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/v1/circles/$circle/locations") { auth(cy) }.status)
        // The grants still exist as records; the evaluator simply finds no active member to apply them to.
        assertEquals(2, client.get("/v1/location/visibility") { auth(ana) }.parse(LocationVisibilityResponse.serializer()).given.size)

        assertEquals(HttpStatusCode.NoContent, client.delete("/v1/location/publish") { auth(ana) }.status)
        assertNull(client.get("/v1/location/visibility") { auth(ana) }.parse(LocationVisibilityResponse.serializer()).latest, "stopping withdraws the point the person no longer stands behind")

        assertEquals(HttpStatusCode.OK, client.mutate<Unit>("/v1/circles/$circle/dissolve", ana).status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/v1/circles/$circle/locations") { auth(ana) }.status)
    }

    @Test
    fun `a session's end withdraws the point its device published`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val circle = client.family(ana, ben)
        client.share(ana, circle, ben)
        client.publish(ana, point(1, clock.instant()))
        assertEquals(1, client.locations(ben, circle).visible.size)
        assertEquals(HttpStatusCode.NoContent, client.post("/v1/auth/logout") { auth(ana) }.status)
        assertTrue(client.locations(ben, circle).visible.isEmpty(), "a signed-out phone's position is not shown to anyone")
    }

    @Test
    fun `the snapshot has a version for polling and no route answers by account id`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val circle = client.family(ana, ben)
        client.share(ana, circle, ben)
        client.publish(ana, point(1, clock.instant()))
        val first = client.get("/v1/circles/$circle/locations") { auth(ben) }
        val etag = first.headers["ETag"]!!
        assertEquals(HttpStatusCode.NotModified, client.get("/v1/circles/$circle/locations") { auth(ben); header("If-None-Match", etag) }.status)
        client.publish(ana, point(2, clock.instant().plusSeconds(1)))
        assertEquals(HttpStatusCode.OK, client.get("/v1/circles/$circle/locations") { auth(ben); header("If-None-Match", etag) }.status)
        assertEquals(HttpStatusCode.NotFound, client.get("/v1/accounts/${ana.accountId}/location") { auth(ben) }.status)
        assertEquals(HttpStatusCode.NotFound, client.get("/v1/circles/${UUID.randomUUID()}/locations") { auth(ben) }.status)
        // Deleting my data removes the point and the trail; the audit line says so without a coordinate.
        assertEquals(HttpStatusCode.NoContent, client.delete("/v1/location/history") { auth(ana) }.status)
        assertTrue(client.locations(ben, circle).visible.isEmpty())
        val audit = backend.db.read { tx -> tx.query("SELECT action FROM location_audit WHERE subject = ? ORDER BY seq", UUID.fromString(ana.accountId)) { it.getString(1) } }
        assertEquals(listOf("ShareGranted", "PublishingStarted", "HistoryDeleted"), audit)
        val columns = backend.db.read { tx -> tx.query("SELECT column_name FROM information_schema.columns WHERE table_name = 'location_audit'") { it.getString(1) } }
        assertTrue(columns.none { it.contains("point") || it.contains("lat") || it.contains("lon") })
    }

    // ---- battery on the wire (2026-11-29, V026) --------------------------------------------------

    @Test
    fun `battery rides the location grant, an impossible level is dropped, a point without one keeps the last`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben"); val cy = signIn(client, "cy")
        val circle = client.family(ana, ben, cy)
        assertEquals(HttpStatusCode.Created, client.share(ana, circle, ben).status)
        val t1 = clock.instant()
        client.publish(ana, point(1, t1).copy(batteryPercent = 84, charging = true))
        val seen = client.locations(ben, circle).visible.single { m -> m.accountId == ana.accountId }
        assertEquals(84, seen.batteryPercent); assertEquals(true, seen.charging); assertEquals(t1, seen.batteryAt)

        // A point without a battery (an older phone) keeps the last one, dated when it was said.
        clock.advance(60)
        client.publish(ana, point(2, t1.plusSeconds(60)))
        val kept = client.locations(ben, circle).visible.single { m -> m.accountId == ana.accountId }
        assertEquals(84, kept.batteryPercent); assertEquals(t1, kept.batteryAt)

        // An impossible level is dropped, not the point.
        clock.advance(60)
        client.publish(ana, point(3, t1.plusSeconds(120)).copy(batteryPercent = 250, charging = false))
        val after = client.locations(ben, circle).visible.single { m -> m.accountId == ana.accountId }
        assertEquals(t1.plusSeconds(120), after.capturedAt)
        assertEquals(84, after.batteryPercent)

        // Cy, in the same circle without a grant, sees no member and so no battery.
        val cySnapshot = client.locations(cy, circle)
        assertTrue(cySnapshot.visible.none { m -> m.accountId == ana.accountId })
        assertTrue(cySnapshot.visible.none { m -> m.batteryPercent != null }, "battery leaked to somebody with no grant")
        // Not in the trail.
        val trailColumns = backend.db.read { tx -> tx.query("SELECT column_name FROM information_schema.columns WHERE table_name = 'location_history'") { it.getString(1) } }
        assertTrue(trailColumns.none { it.contains("battery") })
    }

    // ---- a person's recent trail (2026-11-29) ----------------------------------------------------

    private suspend fun HttpClient.history(grant: SessionGrant, circle: String, member: String): HttpResponse =
        get("/v1/circles/$circle/members/$member/history") { auth(grant) }

    @Test
    fun `the trail is readable only under a live grant, only from when it began, and each read is audited`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben"); val cy = signIn(client, "cy")
        val circle = client.family(ana, ben, cy)
        // Before Ana chose to share, she was somewhere: that is not Ben's to see.
        client.publish(ana, point(1, clock.instant(), lat = 31.50))
        clock.advance(6 * 60)
        val shared = client.share(ana, circle, ben).parse(LocationGrantDto.serializer())
        clock.advance(60)
        client.publish(ana, point(2, clock.instant(), lat = 31.51))
        clock.advance(6 * 60)
        client.publish(ana, point(3, clock.instant(), lat = 31.52, precision = "Approximate", accuracy = 2000f))

        val r = client.history(ben, circle, ana.accountId)
        assertEquals(HttpStatusCode.OK, r.status, r.bodyAsText())
        val trail = r.parse(MemberHistoryResponse.serializer())
        assertEquals(listOf(31.51, 31.52), trail.points.map { it.latitude }, "only points since the grant, oldest first")
        assertEquals(listOf("Precise", "Approximate"), trail.points.map { it.precision })
        assertEquals(ana.accountId, trail.accountId)

        // Nobody else reads it: Cy (no grant), Ana herself through this door, a stranger id, another circle's member.
        assertEquals(HttpStatusCode.NotFound, client.history(cy, circle, ana.accountId).status)
        assertEquals(HttpStatusCode.NotFound, client.history(ana, circle, ana.accountId).status)
        assertEquals(HttpStatusCode.NotFound, client.history(ben, circle, java.util.UUID.randomUUID().toString()).status)
        assertEquals(HttpStatusCode.NotFound, client.history(ana, circle, ben.accountId).status, "Ben never shared with Ana")

        // The read is audited, without a coordinate.
        val audits = backend.db.read { tx -> tx.query("SELECT count(*) FROM location_audit WHERE action = 'HistoryViewed' AND subject = ?", java.util.UUID.fromString(ana.accountId)) { it.getLong(1) } }.single()
        assertEquals(1L, audits)

        // Once Ana stops sharing with Ben, the trail closes too.
        assertEquals(HttpStatusCode.OK, client.delete("/v1/location-grants/${shared.grantId}") { auth(ana) }.status)
        assertEquals(HttpStatusCode.NotFound, client.history(ben, circle, ana.accountId).status)
    }

    // ---- activity on the wire (Phase 17, docs/adr/0046) -----------------------------------------

    private fun pointWithActivity(
        seq: Long,
        at: Instant,
        activity: String?,
        certainty: String?
    ) = LocationPointDto(seq, 31.5204, 74.3587, at, 12f, "Gnss", "Precise", false, null, null, activity, certainty)

    @Test
    fun `activity rides the location grant, and nothing else`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben"); val cy = signIn(client, "cy")
        val circle = client.family(ana, ben, cy)
        // Ana shares with Ben only. Cy is in the same circle and has no grant.
        assertEquals(HttpStatusCode.Created, client.share(ana, circle, ben).status)
        client.publish(ana, pointWithActivity(1, clock.instant(), "Driving", "High"))

        val benSees = client.locations(ben, circle).visible.single { m -> m.accountId == ana.accountId }
        assertEquals("Driving", benSees.activity)
        assertEquals("High", benSees.activityCertainty)
        assertNotNull(benSees.activityAt)

        // Cy sees no activity because Cy sees no member: "not shared" is a fact about consent and is
        // not an activity, so it appears in the unavailable list rather than as Unknown.
        val cySnapshot = client.locations(cy, circle)
        assertTrue(cySnapshot.visible.none { m -> m.accountId == ana.accountId })
        assertTrue(cySnapshot.unavailable.any { m -> m.accountId == ana.accountId })
        assertTrue(!cySnapshot.toString().contains("Driving"), "activity leaked to somebody with no grant")
    }

    @Test
    fun `an upload that cannot classify keeps the last activity rather than erasing it`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val circle = client.family(ana, ben)
        client.share(ana, circle, ben)
        val first = clock.instant()
        client.publish(ana, pointWithActivity(1, first, "Driving", "High"))
        clock.advance(20)
        // No speed, so the phone could not classify. The position is still worth keeping.
        client.publish(ana, pointWithActivity(2, clock.instant(), null, null))

        val seen = client.locations(ben, circle).visible.single { m -> m.accountId == ana.accountId }
        assertEquals("Driving", seen.activity)
        // Dated from the sample it was derived from, so a reader can tell a kept activity from a
        // current one — exactly as it already re-derives position freshness from capturedAt.
        assertEquals(first, seen.activityAt)
    }

    @Test
    fun `an unrecognised or dishonest activity is dropped, and the point is still kept`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val circle = client.family(ana, ben)
        client.share(ana, circle, ben)

        // A kind outside the vocabulary: the position is accepted, the activity is not. An
        // unrecognised activity is exactly as informative as none.
        val r = client.publish(ana, pointWithActivity(1, clock.instant(), "Skateboarding", "High"))
        assertEquals(listOf(1L), r.accepted)
        assertNull(client.locations(ben, circle).visible.single { m -> m.accountId == ana.accountId }.activity)

        // Half a pair is no pair: a kind with no certainty would be read as a confident one.
        clock.advance(20)
        client.publish(ana, pointWithActivity(2, clock.instant(), "Walking", null))
        assertNull(client.locations(ben, circle).visible.single { m -> m.accountId == ana.accountId }.activity)

        // And the one claim the model forbids: high-certainty cycling. Refused here as well as in the
        // domain, so a client that bypasses the domain cannot smuggle it past V014's CHECK.
        clock.advance(20)
        client.publish(ana, pointWithActivity(3, clock.instant(), "Cycling", "High"))
        assertNull(client.locations(ben, circle).visible.single { m -> m.accountId == ana.accountId }.activity)

        // Cycling at a certainty the model does allow goes through.
        clock.advance(20)
        client.publish(ana, pointWithActivity(4, clock.instant(), "Cycling", "Medium"))
        val seen = client.locations(ben, circle).visible.single { m -> m.accountId == ana.accountId }
        assertEquals("Cycling", seen.activity)
        assertEquals("Medium", seen.activityCertainty)
    }

    @Test
    fun `an older client that sends no activity is unaffected`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val circle = client.family(ana, ben)
        client.share(ana, circle, ben)
        // The Phase 12 shape, with no activity fields at all.
        client.publish(ana, point(1, clock.instant()))
        val seen = client.locations(ben, circle).visible.single { m -> m.accountId == ana.accountId }
        assertNull(seen.activity)
        assertNull(seen.activityCertainty)
        assertNull(seen.activityAt)
    }

    @Test
    fun `stopping publishing takes the activity with the position`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val circle = client.family(ana, ben)
        client.share(ana, circle, ben)
        client.publish(ana, pointWithActivity(1, clock.instant(), "Driving", "High"))
        assertEquals(HttpStatusCode.NoContent, client.delete("/v1/location/publish") { auth(ana) }.status)
        // The row is gone, so there is nothing left to say she was driving. A withdrawn position that
        // left an activity behind would be the leak this whole design exists to avoid.
        assertTrue(client.locations(ben, circle).visible.none { m -> m.accountId == ana.accountId })
    }
}
