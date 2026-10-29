package com.cirava.backend.safety

import com.cirava.backend.Backend
import com.cirava.backend.notifications.LocalSinkEmailProvider
import com.cirava.backend.testing.IdentityClient
import com.cirava.backend.testing.IdentityClient.auth
import com.cirava.backend.testing.IdentityClient.parse
import com.cirava.backend.testing.MutableClock
import com.cirava.backend.testing.TestInfra
import com.cirava.contract.v1.CircleMutationResponse
import com.cirava.contract.v1.CreateCircleRequest
import com.cirava.contract.v1.CreateInvitationRequest
import com.cirava.contract.v1.CreateInvitationResponse
import com.cirava.contract.v1.EndSafetySessionRequest
import com.cirava.contract.v1.InvitationTokenRequest
import com.cirava.contract.v1.RaiseSafetyAlertRequest
import com.cirava.contract.v1.ResolveSafetyAlertRequest
import com.cirava.contract.v1.SafetyAlertCauses
import com.cirava.contract.v1.SafetyAlertResponse
import com.cirava.contract.v1.SafetyDeliveryStatuses
import com.cirava.contract.v1.SafetyLimits
import com.cirava.contract.v1.DeviceFactKinds
import com.cirava.contract.v1.PublishFactRequest
import com.cirava.contract.v1.SafetySessionKinds
import com.cirava.contract.v1.SafetySessionResponse
import com.cirava.contract.v1.SafetyStateResponse
import com.cirava.app.domain.safety.SafetyAlertState
import com.cirava.app.domain.safety.SafetySessionState
import com.cirava.contract.v1.SessionGrant
import com.cirava.contract.v1.StartSafetySessionRequest
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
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
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.time.Duration
import java.util.UUID

/**
 * Safety end to end (docs/adr/0045).
 *
 * What these check is what the feature promises rather than CRUD: that an alert reaches the people it
 * is for and nobody else, that the subject alone ends their own workflow while the audience alone
 * acknowledges it, that nothing claims a recipient received anything they did not say they received,
 * that the **server** now notices a missed deadline a flat phone could not, and — checked as text —
 * that no coordinate is anywhere on this wire.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SafetyFlowTest {

    private val sink = LocalSinkEmailProvider()
    private val clock = MutableClock()
    private val backend: Backend = TestInfra.backend(clock, email = sink)
    private val json = IdentityClient.json

    @BeforeEach
    fun clean() { runBlocking { TestInfra.clear(backend.db) }; TestInfra.clearRedis(); sink.clear() }

    @AfterAll
    fun close() = backend.close()

    private fun HttpRequestBuilder.idempotent() = header("Idempotency-Key", UUID.randomUUID().toString())

    private suspend fun signIn(client: HttpClient, name: String) =
        IdentityClient.signIn(client, sink, "$name@example.com", IdentityClient.device("device-safe-$name-1", name)).session

    private suspend fun <T> HttpClient.mutate(path: String, grant: SessionGrant, serializer: KSerializer<T>? = null, body: T? = null): HttpResponse =
        post(path) { auth(grant); idempotent(); contentType(ContentType.Application.Json); setBody(if (serializer != null && body != null) json.encodeToString(serializer, body) else "{}") }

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

    private suspend fun HttpClient.startCheckIn(
        grant: SessionGrant,
        circle: String,
        minutes: Long = 30,
        note: String? = null,
        id: String = UUID.randomUUID().toString()
    ): HttpResponse = post("/v1/circles/$circle/safety/sessions") {
        auth(grant); idempotent(); contentType(ContentType.Application.Json)
        setBody(json.encodeToString(StartSafetySessionRequest.serializer(), StartSafetySessionRequest(
            sessionId = id, kind = SafetySessionKinds.CHECK_IN, note = note,
            createdAt = clock.instant(), expectedUntil = clock.instant().plusSeconds(minutes * 60)
        )))
    }

    private suspend fun HttpClient.requestHelp(grant: SessionGrant, circle: String, id: String = UUID.randomUUID().toString()): HttpResponse =
        post("/v1/circles/$circle/safety/alerts") {
            auth(grant); idempotent(); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(RaiseSafetyAlertRequest.serializer(), RaiseSafetyAlertRequest(
                alertId = id, cause = SafetyAlertCauses.HELP_REQUESTED, createdAt = clock.instant()
            )))
        }

    /**
     * The server's own safety state, read without a session.
     *
     * Used only after the clock has been advanced. A jump of half an hour also expires the access
     * token, so an HTTP read there would fail with a 401 about sessions rather than telling us
     * anything about safety — and reading the service directly is what the assertion is actually
     * about: what the server now believes.
     */
    private suspend fun serverSafety(circle: String): Pair<List<com.cirava.app.domain.safety.SafetySession>, List<com.cirava.app.domain.safety.SafetyAlert>> =
        backend.db.read { tx ->
            SafetyStore.sessionsIn(tx, UUID.fromString(circle), SafetyLimits.MAX_RECORDS) to
                SafetyStore.alertsIn(tx, UUID.fromString(circle), SafetyLimits.MAX_RECORDS)
        }

    private suspend fun HttpClient.safetyOf(grant: SessionGrant, circle: String): SafetyStateResponse {
        val r = get("/v1/circles/$circle/safety") { auth(grant) }
        assertEquals(HttpStatusCode.OK, r.status, r.bodyAsText())
        return r.parse(SafetyStateResponse.serializer())
    }

    // ---- the subject's own workflow -----------------------------------------------------------------

    @Test
    fun `a check-in is the subject's to start and the audience's to see`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben"); val stranger = signIn(client, "stranger")
        val family = client.family(ana, ben)

        val started = client.startCheckIn(ana, family, note = "walking home")
        assertEquals(HttpStatusCode.Created, started.status, started.bodyAsText())
        val session = started.parse(SafetySessionResponse.serializer()).session
        assertEquals("Active", session.state)
        assertEquals("walking home", session.note, "the subject's own words, kept")

        assertEquals(1, client.safetyOf(ben, family).sessions.size, "her circle can see it")
        assertEquals(HttpStatusCode.Forbidden, client.get("/v1/circles/$family/safety") { auth(stranger) }.status)
    }

    @Test
    fun `a retried start is the same check-in, not a second one`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val family = client.family(ana)
        val id = UUID.randomUUID().toString()

        assertEquals(HttpStatusCode.Created, client.startCheckIn(ana, family, id = id).status)
        assertEquals(HttpStatusCode.Created, client.startCheckIn(ana, family, id = id).status)
        assertEquals(1, client.safetyOf(ana, family).sessions.size, "one session, once")
    }

    @Test
    fun `only the subject starts a check-in, and only the subject ends it`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val session = client.startCheckIn(ana, family).parse(SafetySessionResponse.serializer()).session

        suspend fun end(grant: SessionGrant, state: String) = client.post("/v1/safety/sessions/${session.sessionId}") {
            auth(grant); idempotent(); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(EndSafetySessionRequest.serializer(), EndSafetySessionRequest(state)))
        }

        val bens = end(ben, "Completed")
        assertEquals(HttpStatusCode.Forbidden, bens.status, bens.bodyAsText())
        assertTrue(bens.bodyAsText().contains("NotTheSubject"))

        assertEquals(HttpStatusCode.OK, end(ana, "Completed").status)
        assertEquals("Completed", client.safetyOf(ana, family).sessions.single().state)
        // Idempotent: confirming twice is the same confirmation.
        assertEquals(HttpStatusCode.OK, end(ana, "Completed").status)
    }

    @Test
    fun `a person cannot declare themselves missed`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val family = client.family(ana)
        val session = client.startCheckIn(ana, family).parse(SafetySessionResponse.serializer()).session

        // A miss is *observed*, never asked for. Letting somebody claim it would make the word mean
        // nothing, and the audience relies on it meaning something.
        val attempt = client.post("/v1/safety/sessions/${session.sessionId}") {
            auth(ana); idempotent(); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(EndSafetySessionRequest.serializer(), EndSafetySessionRequest("Missed")))
        }
        assertEquals(HttpStatusCode.BadRequest, attempt.status, attempt.bodyAsText())
    }

    @Test
    fun `a check-in nobody could keep is refused`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val family = client.family(ana)

        assertEquals(HttpStatusCode.BadRequest, client.startCheckIn(ana, family, minutes = 1).status, "under five minutes")
        assertEquals(HttpStatusCode.BadRequest, client.startCheckIn(ana, family, minutes = 60 * 48).status, "over a day")
        assertEquals(HttpStatusCode.Created, client.startCheckIn(ana, family, minutes = 30).status)
    }

    // ---- alerts ---------------------------------------------------------------------------------------

    @Test
    fun `an alert says Sent because the server holds it, and nothing more than that`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)

        val raised = client.requestHelp(ana, family)
        assertEquals(HttpStatusCode.Created, raised.status, raised.bodyAsText())
        val alert = raised.parse(SafetyAlertResponse.serializer()).alert

        assertEquals("Open", alert.state)
        assertEquals(SafetyDeliveryStatuses.SENT, alert.deliveries[ben.accountId], "the server accepted it for Ben")
        assertNull(alert.deliveries[ana.accountId], "the subject is not their own audience")
        assertTrue(alert.acknowledgements.isEmpty(), "nobody has looked yet, and it does not pretend otherwise")
    }

    @Test
    fun `the audience acknowledges and the subject resolves, and neither does the other's job`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val alert = client.requestHelp(ana, family).parse(SafetyAlertResponse.serializer()).alert

        // The subject cannot acknowledge their own alarm: it would be a record of nobody having looked.
        val herOwn = client.post("/v1/safety/alerts/${alert.alertId}/acknowledge") { auth(ana); idempotent() }
        assertEquals(HttpStatusCode.Forbidden, herOwn.status, herOwn.bodyAsText())
        assertTrue(herOwn.bodyAsText().contains("CannotActOnSelf"))

        val acknowledged = client.post("/v1/safety/alerts/${alert.alertId}/acknowledge") { auth(ben); idempotent() }
        assertEquals(HttpStatusCode.OK, acknowledged.status, acknowledged.bodyAsText())
        val seen = acknowledged.parse(SafetyAlertResponse.serializer()).alert
        assertEquals("Acknowledged", seen.state)
        assertEquals(ben.accountId, seen.acknowledgements.single().accountId)
        // An acknowledgement is the strongest proof there is that it arrived, so the status says so.
        assertEquals(SafetyDeliveryStatuses.ACKNOWLEDGED, seen.deliveries[ben.accountId])

        // The audience cannot resolve it. How it ended is the subject's to say.
        suspend fun resolve(grant: SessionGrant) = client.post("/v1/safety/alerts/${alert.alertId}/resolve") {
            auth(grant); idempotent(); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(ResolveSafetyAlertRequest.serializer(), ResolveSafetyAlertRequest("ConfirmedOkay")))
        }
        assertEquals(HttpStatusCode.Forbidden, resolve(ben).status)
        assertEquals(HttpStatusCode.OK, resolve(ana).status)
        val resolved = client.safetyOf(ana, family).alerts.single()
        assertEquals("Resolved", resolved.state)
        assertEquals("ConfirmedOkay", resolved.resolution)
    }

    @Test
    fun `acknowledging twice changes nothing`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val alert = client.requestHelp(ana, family).parse(SafetyAlertResponse.serializer()).alert

        repeat(3) { assertEquals(HttpStatusCode.OK, client.post("/v1/safety/alerts/${alert.alertId}/acknowledge") { auth(ben); idempotent() }.status) }
        assertEquals(1, client.safetyOf(ana, family).alerts.single().acknowledgements.size, "one person, one acknowledgement")
    }

    @Test
    fun `an alert belongs to its circle and nobody outside it`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben"); val stranger = signIn(client, "stranger")
        val family = client.family(ana, ben)
        client.family(stranger)
        val alert = client.requestHelp(ana, family).parse(SafetyAlertResponse.serializer()).alert

        val attempt = client.post("/v1/safety/alerts/${alert.alertId}/acknowledge") { auth(stranger); idempotent() }
        assertEquals(HttpStatusCode.Forbidden, attempt.status, attempt.bodyAsText())
    }

    @Test
    fun `losing the circle loses the safety state`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        client.requestHelp(ana, family)
        assertEquals(1, client.safetyOf(ben, family).alerts.size)

        assertEquals(HttpStatusCode.OK, client.mutate<String>("/v1/circles/$family/members/${ben.accountId}/remove", ana).status)

        // Circle standing is the authority, so the answer changes without anybody having to remember
        // to update the safety records as well.
        assertEquals(HttpStatusCode.Forbidden, client.get("/v1/circles/$family/safety") { auth(ben) }.status)
    }

    // ---- the server noticing ---------------------------------------------------------------------------

    @Test
    fun `the server notices a deadline the subject's phone could not`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        client.startCheckIn(ana, family, minutes = 30)

        // Her phone is off. Before Phase 16 only that phone could notice the deadline, so a flat
        // battery meant nobody was told at all — the exact circumstance a check-in exists for.
        clock.advance(31 * 60)
        val upkeep = backend.safety.runUpkeep(Duration.ofHours(SafetyLimits.RETENTION_HOURS))

        assertEquals(1, upkeep.missed.size, "the server saw it")
        // Read through the service rather than over HTTP: advancing the clock half an hour also
        // expires the access token, and a 401 here would be about sessions rather than about safety.
        val session = serverSafety(family).first.single()
        assertEquals(SafetySessionState.Missed, session.state)
        assertNotNull(session.missedObservedAt)
        // Observed when it was *noticed*, not when the deadline passed: a phone that was off does not
        // make the observation retroactive, and the gap is shown rather than hidden.
        assertEquals(clock.instant(), session.missedObservedAt)
    }

    @Test
    fun `the phone noticing a miss the server already noticed is the same alert, not a second one`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val session = client.startCheckIn(ana, family, minutes = 30).parse(SafetySessionResponse.serializer()).session

        clock.advance(31 * 60)
        backend.safety.runUpkeep(Duration.ofHours(SafetyLimits.RETENTION_HOURS))
        val serverAlert = serverSafety(family).second.single()

        // Her phone wakes, evaluates the same deadline, and raises the miss under its own id. Before
        // this was fixed that became a second alert: Ben, and every emergency contact, told twice.
        val fromPhone = com.cirava.app.domain.safety.SafetyAlert(
            id = com.cirava.app.domain.safety.SafetyAlertId(UUID.randomUUID().toString()),
            subject = com.cirava.app.domain.identity.AccountId(ana.accountId),
            audience = com.cirava.app.domain.circle.CircleId(family),
            cause = com.cirava.app.domain.safety.SafetyAlertCause.MissedCheckIn(com.cirava.app.domain.safety.SafetySessionId(session.sessionId)),
            createdAt = clock.instant()
        )
        val answered = backend.safety.raiseAlert(UUID.fromString(ana.accountId), fromPhone)

        val alert = (answered as com.cirava.backend.safety.SafetyOutcome<com.cirava.backend.safety.SafetyFanOut<com.cirava.app.domain.safety.SafetyAlert>>).let { it as com.cirava.backend.safety.SafetyOutcome.Ok }.value.value
        assertEquals(serverAlert.id, alert.id, "the phone is answered with the alert that already exists")
        assertEquals(1, serverSafety(family).second.size, "one miss, one alert")
    }

    private suspend fun HttpClient.raise(grant: SessionGrant, circle: String, cause: String, sessionId: String?, id: String = UUID.randomUUID().toString()): HttpResponse =
        post("/v1/circles/$circle/safety/alerts") {
            auth(grant); idempotent(); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(RaiseSafetyAlertRequest.serializer(), RaiseSafetyAlertRequest(alertId = id, cause = cause, sessionId = sessionId, createdAt = clock.instant())))
        }

    @Test
    fun `a journey off its route raises one deviation, and a later miss is still its own alert`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val session = client.startCheckIn(ana, family, minutes = 30).parse(SafetySessionResponse.serializer()).session

        val first = client.raise(ana, family, SafetyAlertCauses.ROUTE_DEVIATION, session.sessionId)
        assertEquals(HttpStatusCode.Created, first.status, first.bodyAsText())
        val again = client.raise(ana, family, SafetyAlertCauses.ROUTE_DEVIATION, session.sessionId)
        assertEquals(first.parse(SafetyAlertResponse.serializer()).alert.alertId, again.parse(SafetyAlertResponse.serializer()).alert.alertId, "one deviation per journey")

        val seen = client.safetyOf(ben, family).alerts.single()
        assertEquals(SafetyAlertCauses.ROUTE_DEVIATION, seen.cause, "never reported to Ben as a request for help")
        assertEquals(session.sessionId, seen.sessionId)

        clock.advance(31 * 60)
        backend.safety.runUpkeep(Duration.ofHours(SafetyLimits.RETENTION_HOURS))
        val causes = serverSafety(family).second.map { it.cause::class.simpleName }.toSet()
        assertEquals(setOf("RouteDeviation", "MissedCheckIn"), causes, "the deviation did not stand in for the miss")
    }

    @Test
    fun `a watch the server cannot store is refused, never silently dropped`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val family = client.family(ana)
        // Before this the store turned a malformed id into "watches nothing": the check-in started,
        // arrival could never end it, and she would be reported missed after getting home.
        val r = client.post("/v1/circles/$family/safety/sessions") {
            auth(ana); idempotent(); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(StartSafetySessionRequest.serializer(), StartSafetySessionRequest(
                sessionId = UUID.randomUUID().toString(), kind = SafetySessionKinds.CHECK_IN, createdAt = clock.instant(),
                expectedUntil = clock.instant().plusSeconds(1800), destinationPlaceId = "home"
            )))
        }
        assertEquals(HttpStatusCode.BadRequest, r.status, r.bodyAsText())
        assertTrue(client.safetyOf(ana, family).sessions.isEmpty())
    }

    @Test
    fun `a deviation needs a journey that is still under way, and an unknown cause is refused`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val family = client.family(ana)
        assertEquals(HttpStatusCode.NotFound, client.raise(ana, family, SafetyAlertCauses.ROUTE_DEVIATION, UUID.randomUUID().toString()).status)
        assertEquals(HttpStatusCode.BadRequest, client.raise(ana, family, SafetyAlertCauses.ROUTE_DEVIATION, null).status, "a deviation names its journey")
        // The old parser read any unrecognised cause as a request for help.
        assertEquals(HttpStatusCode.BadRequest, client.raise(ana, family, "Earthquake", null).status)

        val session = client.startCheckIn(ana, family, minutes = 30).parse(SafetySessionResponse.serializer()).session
        client.post("/v1/safety/sessions/${session.sessionId}") {
            auth(ana); idempotent(); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(EndSafetySessionRequest.serializer(), EndSafetySessionRequest("Completed")))
        }
        assertEquals(HttpStatusCode.Conflict, client.raise(ana, family, SafetyAlertCauses.ROUTE_DEVIATION, session.sessionId).status, "a finished journey cannot deviate")
    }

    @Test
    fun `a phone cannot declare missed a check-in the server knows ended well`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val session = client.startCheckIn(ana, family, minutes = 30).parse(SafetySessionResponse.serializer()).session
        client.post("/v1/safety/sessions/${session.sessionId}") {
            auth(ana); idempotent(); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(EndSafetySessionRequest.serializer(), EndSafetySessionRequest("Completed")))
        }

        // Her phone was offline when she confirmed from another device, and still holds the session
        // as running. At the deadline it decides she missed it.
        val late = client.post("/v1/circles/$family/safety/alerts") {
            auth(ana); idempotent(); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(RaiseSafetyAlertRequest.serializer(), RaiseSafetyAlertRequest(
                alertId = UUID.randomUUID().toString(), cause = SafetyAlertCauses.MISSED_CHECK_IN,
                sessionId = session.sessionId, createdAt = clock.instant()
            )))
        }

        assertEquals(HttpStatusCode.Conflict, late.status, late.bodyAsText())
        assertTrue(client.safetyOf(ben, family).alerts.isEmpty(), "Ben is not told she missed a check-in she completed")
    }

    @Test
    fun `a completed check-in is never noticed as missed`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val family = client.family(ana)
        val session = client.startCheckIn(ana, family, minutes = 30).parse(SafetySessionResponse.serializer()).session
        client.post("/v1/safety/sessions/${session.sessionId}") {
            auth(ana); idempotent(); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(EndSafetySessionRequest.serializer(), EndSafetySessionRequest("Completed")))
        }

        clock.advance(31 * 60)
        assertTrue(backend.safety.runUpkeep(Duration.ofHours(SafetyLimits.RETENTION_HOURS)).missed.isEmpty())
        assertEquals(SafetySessionState.Completed, serverSafety(family).first.single().state)
    }

    @Test
    fun `a finished record is dropped once it is old enough`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val family = client.family(ana)
        val session = client.startCheckIn(ana, family, minutes = 30).parse(SafetySessionResponse.serializer()).session
        client.post("/v1/safety/sessions/${session.sessionId}") {
            auth(ana); idempotent(); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(EndSafetySessionRequest.serializer(), EndSafetySessionRequest("Completed")))
        }

        // A safety record answers "does somebody need attention right now". Afterwards it is a record
        // of somebody's day, which this product does not keep.
        clock.advance(Duration.ofHours(SafetyLimits.RETENTION_HOURS + 1).seconds)
        backend.safety.runUpkeep(Duration.ofHours(SafetyLimits.RETENTION_HOURS))
        assertTrue(serverSafety(family).first.isEmpty())
    }

    // ---- privacy ---------------------------------------------------------------------------------------

    @Test
    fun `no coordinate is anywhere on the safety wire`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        client.startCheckIn(ana, family, note = "walking home")
        client.requestHelp(ana, family)

        // Read as text, so a field carrying geometry could not be added without this failing. A safety
        // record says somebody needs attention; where they are is the location cloud's question under
        // its own grant, and an alert must never become a way around that.
        val body = client.get("/v1/circles/$family/safety") { auth(ben) }.bodyAsText()
        for (forbidden in listOf("latitude", "longitude", "coordinate", "polyline", "accuracy", "\"lat\"", "\"lon\"")) {
            assertFalse(body.contains(forbidden, ignoreCase = true), "safety response contains $forbidden: $body")
        }
    }

    // ---- arriving ends the session (Phase 18, 18-B) -------------------------------------------------

    private suspend fun HttpClient.startCheckInWatching(
        grant: SessionGrant,
        circle: String,
        placeId: String,
        minutes: Long = 30,
        id: String = UUID.randomUUID().toString()
    ): HttpResponse = post("/v1/circles/$circle/safety/sessions") {
        auth(grant); idempotent(); contentType(ContentType.Application.Json)
        setBody(json.encodeToString(StartSafetySessionRequest.serializer(), StartSafetySessionRequest(
            sessionId = id, kind = SafetySessionKinds.CHECK_IN, createdAt = clock.instant(),
            expectedUntil = clock.instant().plusSeconds(minutes * 60), destinationPlaceId = placeId
        )))
    }

    /** The subject's own phone saying it arrived, through the real fact endpoint. */
    private suspend fun HttpClient.arriveAt(grant: SessionGrant, placeId: String): HttpResponse =
        post("/v1/facts") {
            auth(grant); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(PublishFactRequest.serializer(), PublishFactRequest(
                factId = UUID.randomUUID().toString(), kind = DeviceFactKinds.PLACE_ENTERED,
                at = clock.instant(), referenceId = placeId
            )))
        }

    @Test
    fun `arriving where you said you were going completes the check-in`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val home = UUID.randomUUID().toString()

        val started = client.startCheckInWatching(ana, family, home)
        assertEquals(HttpStatusCode.Created, started.status, started.bodyAsText())

        val arrived = client.arriveAt(ana, home)
        assertEquals(HttpStatusCode.OK, arrived.status, arrived.bodyAsText())

        // The persisted row, not the response body: this is the state a watcher's screen reads.
        val (sessions, alerts) = serverSafety(family)
        assertEquals(SafetySessionState.Completed, sessions.single().state)
        assertNotNull(sessions.single().endedAt)
        assertTrue(alerts.isEmpty(), "arriving raises nothing")
    }

    @Test
    fun `arriving somewhere else leaves the check-in running`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val home = UUID.randomUUID().toString()
        client.startCheckInWatching(ana, family, home)

        // The shop, not home. A session that ended on *any* arrival would be worse than one that
        // never ended by itself: it would quietly stop watching while the person was still out.
        client.arriveAt(ana, UUID.randomUUID().toString())

        assertEquals(SafetySessionState.Active, serverSafety(family).first.single().state)
    }

    @Test
    fun `one person arriving does not end another person's session`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val home = UUID.randomUUID().toString()
        client.startCheckInWatching(ana, family, home)

        // Ben's phone reaching a place with the same id must not end Ana's session. The lookup is by
        // subject for exactly this reason -- a fact names no session, and could not be made to.
        client.arriveAt(ben, home)

        assertEquals(SafetySessionState.Active, serverSafety(family).first.single().state)
    }

    @Test
    fun `arriving after the alert closes the session and leaves the alert for a person`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val home = UUID.randomUUID().toString()
        client.startCheckInWatching(ana, family, home, minutes = 10)

        // The deadline passes and the sweep tells everybody.
        clock.advance(20 * 60)
        backend.safety.runUpkeep(Duration.ofHours(SafetyLimits.RETENTION_HOURS))
        assertEquals(1, serverSafety(family).second.size)

        // Now she gets home. The session closes; the alert does **not** evaporate -- people were
        // told, they are owed an answer from a person, and an alert that withdrew itself would
        // teach them that alerts mean nothing.
        backend.safety.onArrivedAtPlace(UUID.fromString(ana.accountId), home)

        val (sessions, alerts) = serverSafety(family)
        assertEquals(SafetySessionState.Missed, sessions.single().state, "a missed session stays missed; arriving is not a time machine")
        assertEquals(1, alerts.size)
        assertEquals(SafetyAlertState.Open, alerts.single().state)
    }

    @Test
    fun `the same arrival twice ends the session once`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val home = UUID.randomUUID().toString()
        client.startCheckInWatching(ana, family, home)

        client.arriveAt(ana, home)
        val endedAt = serverSafety(family).first.single().endedAt
        // A phone that re-sends, or crosses the boundary again, must not move the ending time or
        // emit a second event. Completed is terminal and the transition table refuses it.
        client.arriveAt(ana, home)

        val session = serverSafety(family).first.single()
        assertEquals(SafetySessionState.Completed, session.state)
        assertEquals(endedAt, session.endedAt, "the first arrival is the one that counts")
    }

    @Test
    fun `a trip arriving completes the session watching it`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val tripId = UUID.randomUUID().toString()

        // A journey session watching a real trip, started through the real trip route.
        client.post("/v1/trips") {
            auth(ana); idempotent(); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(com.cirava.contract.v1.StartTripRequest.serializer(),
                com.cirava.contract.v1.StartTripRequest(tripId = tripId, destinationLabel = "The clinic", startedAt = clock.instant())))
        }
        client.post("/v1/circles/$family/safety/sessions") {
            auth(ana); idempotent(); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(StartSafetySessionRequest.serializer(), StartSafetySessionRequest(
                sessionId = UUID.randomUUID().toString(), kind = SafetySessionKinds.CHECK_IN,
                createdAt = clock.instant(), expectedUntil = clock.instant().plusSeconds(3600), tripId = tripId
            )))
        }
        assertEquals(SafetySessionState.Active, serverSafety(family).first.single().state)

        // The trip arrives, through the trip system -- not by telling safety directly. This is the
        // assertion that the seam is actually connected: `ArrivalBus` is wired in `Application`, and
        // a wiring nobody crosses in a test is the defect this project keeps finding.
        val arrived = client.post("/v1/trips/$tripId/progress") {
            auth(ana); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(com.cirava.contract.v1.UpdateTripRequest.serializer(),
                com.cirava.contract.v1.UpdateTripRequest(state = "Arriving", updatedAt = clock.instant().plusSeconds(300))))
        }
        assertEquals(HttpStatusCode.OK, arrived.status, arrived.bodyAsText())

        val (sessions, alerts) = serverSafety(family)
        assertEquals(SafetySessionState.Completed, sessions.single().state, "arriving ended the session that was watching the trip")
        assertTrue(alerts.isEmpty(), "arriving raises nothing")
    }

    @Test
    fun `another person's trip arriving does not end this session`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val tripId = UUID.randomUUID().toString()
        client.post("/v1/circles/$family/safety/sessions") {
            auth(ana); idempotent(); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(StartSafetySessionRequest.serializer(), StartSafetySessionRequest(
                sessionId = UUID.randomUUID().toString(), kind = SafetySessionKinds.CHECK_IN,
                createdAt = clock.instant(), expectedUntil = clock.instant().plusSeconds(3600), tripId = tripId
            )))
        }

        // Ben starts a trip carrying the same id and arrives. The lookup checks the subject as well
        // as the trip, so Ana's session is untouched.
        client.post("/v1/trips") {
            auth(ben); idempotent(); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(com.cirava.contract.v1.StartTripRequest.serializer(),
                com.cirava.contract.v1.StartTripRequest(tripId = tripId, destinationLabel = "Elsewhere", startedAt = clock.instant())))
        }
        backend.safety.onTripArrived(UUID.fromString(ben.accountId), tripId)

        assertEquals(SafetySessionState.Active, serverSafety(family).first.single().state)
    }

    @Test
    fun `a session watching both a place and a trip is refused`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val r = client.post("/v1/circles/$family/safety/sessions") {
            auth(ana); idempotent(); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(StartSafetySessionRequest.serializer(), StartSafetySessionRequest(
                sessionId = UUID.randomUUID().toString(), kind = SafetySessionKinds.CHECK_IN,
                createdAt = clock.instant(), expectedUntil = clock.instant().plusSeconds(600),
                destinationPlaceId = UUID.randomUUID().toString(), tripId = UUID.randomUUID().toString()
            )))
        }
        assertEquals(HttpStatusCode.BadRequest, r.status, r.bodyAsText())
    }
}
