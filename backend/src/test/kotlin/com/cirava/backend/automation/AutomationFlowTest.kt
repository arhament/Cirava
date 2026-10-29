package com.cirava.backend.automation

import com.cirava.app.domain.activity.ActivityFact
import com.cirava.app.domain.activity.FactKind
import com.cirava.app.domain.automation.Automation
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.backend.Backend
import com.cirava.backend.notifications.LocalSinkEmailProvider
import com.cirava.backend.testing.IdentityClient
import com.cirava.backend.testing.IdentityClient.auth
import com.cirava.backend.testing.IdentityClient.errorReason
import com.cirava.backend.testing.IdentityClient.parse
import com.cirava.backend.testing.MutableClock
import com.cirava.backend.testing.TestInfra
import com.cirava.contract.v1.ActionDto
import com.cirava.contract.v1.AutomationExecutionsResponse
import com.cirava.contract.v1.AutomationLimits
import com.cirava.contract.v1.AutomationOutcomes
import com.cirava.contract.v1.AutomationReasons
import com.cirava.contract.v1.AutomationResponseBody
import com.cirava.contract.v1.AutomationsResponse
import com.cirava.contract.v1.ConditionDto
import com.cirava.contract.v1.CreateAutomationRequest
import com.cirava.contract.v1.CreateInvitationRequest
import com.cirava.contract.v1.CreateInvitationResponse
import com.cirava.contract.v1.InvitationTokenRequest
import com.cirava.contract.v1.SessionGrant
import com.cirava.contract.v1.SetAutomationEnabledRequest
import com.cirava.contract.v1.TriggerDto
import com.cirava.contract.v1.UpdateAutomationRequest
import io.ktor.client.HttpClient
import io.ktor.client.request.delete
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
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/**
 * Automation on the server (docs/adr/0046): rules, the pipeline, and the one property the whole
 * subsystem exists to guarantee — **a rule is an intent, never a grant.**
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AutomationFlowTest {
    private val clock = MutableClock()
    private val sink = LocalSinkEmailProvider()

    /** Records what rules actually did, so a test can tell "fired" from "was refused". */
    private val performed = mutableListOf<String>()
    private val actions = object : AutomationActions {
        override suspend fun perform(rule: Automation, fact: ActivityFact) {
            performed += "${rule.id.value}:${fact.factId}"
        }
    }

    private val backend: Backend = TestInfra.backend(clock, email = sink)
    private val automations = AutomationService(backend.db, backend.outboxWriter, clock, actions)
    private val json = IdentityClient.json

    @BeforeEach
    fun clean() {
        runBlocking { TestInfra.clear(backend.db) }
        sink.clear()
        performed.clear()
    }

    @AfterAll
    fun close() = backend.close()

    private suspend fun signIn(client: HttpClient, name: String) =
        IdentityClient.signIn(client, sink, "$name@example.com", IdentityClient.device("device-test-$name-1", name)).session

    private suspend fun HttpClient.family(owner: SessionGrant, vararg others: SessionGrant): String {
        val created = post("/v1/circles") {
            auth(owner); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(com.cirava.contract.v1.CreateCircleRequest.serializer(), com.cirava.contract.v1.CreateCircleRequest("Family", "Permanent")))
            headers.append("Idempotency-Key", UUID.randomUUID().toString())
        }
        val circle = Regex("\"circleId\":\"([^\"]+)\"").find(created.bodyAsText())!!.groupValues[1]
        others.forEach { other ->
            val inv = post("/v1/circles/$circle/invitations") {
                auth(owner); contentType(ContentType.Application.Json)
                setBody(json.encodeToString(CreateInvitationRequest.serializer(), CreateInvitationRequest(other.accountId)))
                headers.append("Idempotency-Key", UUID.randomUUID().toString())
            }.parse(CreateInvitationResponse.serializer())
            post("/v1/invitations/accept") {
                auth(other); contentType(ContentType.Application.Json)
                setBody(json.encodeToString(InvitationTokenRequest.serializer(), InvitationTokenRequest(inv.token)))
                headers.append("Idempotency-Key", UUID.randomUUID().toString())
            }
        }
        return circle
    }

    private suspend fun HttpClient.create(
        grant: SessionGrant,
        id: String = UUID.randomUUID().toString(),
        circleId: String? = null,
        subjectId: String? = null,
        trigger: TriggerDto = TriggerDto.StartsDriving,
        conditions: List<ConditionDto> = emptyList(),
        action: ActionDto = ActionDto.RemindMe,
        cooldownSeconds: Long? = 0
    ): HttpResponse = post("/v1/automations") {
        auth(grant); contentType(ContentType.Application.Json)
        setBody(
            json.encodeToString(
                CreateAutomationRequest.serializer(),
                CreateAutomationRequest(id, circleId, subjectId, trigger, conditions, action, cooldownSeconds)
            )
        )
    }

    private fun fact(
        subject: String,
        kind: FactKind = FactKind.DrivingStarted,
        circleId: String? = null,
        factId: String = UUID.randomUUID().toString(),
        // Supplied at construction rather than copied in afterwards: the domain refuses a fact that
        // names something without its reference, and `require` fires before any `copy` can fix it.
        reference: String? = null
    ) = ActivityFact(factId, kind, AccountId(subject), circleId?.let { CircleId(it) }, clock.instant(), referenceId = reference)

    // ---- rules -----------------------------------------------------------------------------------

    @Test
    fun `a rule is created once, and a retried create is the same rule answered 200`() = TestInfra.app(backend) {
        val me = signIn(client, "me")
        val id = UUID.randomUUID().toString()
        val first = client.create(me, id)
        assertEquals(HttpStatusCode.Created, first.status, first.bodyAsText())
        val body = first.parse(AutomationResponseBody.serializer())
        assertFalse(body.duplicate)
        assertEquals(1, body.automation.version)

        // A client that lost the response must be able to retry without wondering what it did.
        val again = client.create(me, id)
        assertEquals(HttpStatusCode.OK, again.status)
        assertTrue(again.parse(AutomationResponseBody.serializer()).duplicate)
        assertEquals(1, client.get("/v1/automations") { auth(me) }.parse(AutomationsResponse.serializer()).automations.size)
    }

    @Test
    fun `a rule Cirava does not understand is refused, rather than stored and never fired`() = TestInfra.app(backend) {
        val me = signIn(client, "me")
        // The point of a typed document. A trigger kind this server has never heard of is a decode
        // failure, not a rule that sits there doing nothing while its author waits.
        val r = client.post("/v1/automations") {
            auth(me); contentType(ContentType.Application.Json)
            setBody("""{"automationId":"${UUID.randomUUID()}","trigger":{"type":"whenTheMoonIsFull"},"action":{"type":"remindMe"}}""")
        }
        assertEquals(HttpStatusCode.BadRequest, r.status)
        assertEquals(AutomationReasons.MALFORMED, r.errorReason())
    }

    @Test
    fun `a personal rule cannot carry an action that needs a circle`() = TestInfra.app(backend) {
        val me = signIn(client, "me")
        // Refused at creation, because a rule that can never run is a rule somebody wrote by accident.
        val r = client.create(me, action = ActionDto.NotifyCircle)
        assertEquals(HttpStatusCode.BadRequest, r.status)
        assertEquals(AutomationReasons.MALFORMED, r.errorReason())
    }

    @Test
    fun `a circle rule cannot carry a condition only a device can answer`() = TestInfra.app(backend) {
        val me = signIn(client, "me")
        val circle = client.family(me)
        // Refused rather than ignored: a rule that silently drops one of its own conditions does
        // something its author did not ask for. A battery level is a device fact.
        val r = client.create(me, circleId = circle, action = ActionDto.NotifyCircle, conditions = listOf(ConditionDto.BatteryBelow(20)))
        assertEquals(HttpStatusCode.BadRequest, r.status)
        assertEquals(AutomationReasons.DEVICE_ONLY_CONDITION, r.errorReason())
        // And a personal rule may carry it, because the device that owns it will evaluate it.
        assertEquals(HttpStatusCode.Created, client.create(me, conditions = listOf(ConditionDto.BatteryBelow(20))).status)
    }

    @Test
    fun `an edit makes a new version, and a stale edit is refused rather than merged`() = TestInfra.app(backend) {
        val me = signIn(client, "me")
        val id = UUID.randomUUID().toString()
        client.create(me, id)

        val edited = client.post("/v1/automations/$id") {
            auth(me); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(UpdateAutomationRequest.serializer(), UpdateAutomationRequest(1, TriggerDto.StopsDriving, emptyList(), ActionDto.RemindMe, 0)))
        }
        assertEquals(HttpStatusCode.OK, edited.status, edited.bodyAsText())
        assertEquals(2, edited.parse(AutomationResponseBody.serializer()).automation.version)

        // Two phones editing one rule must not silently produce a third rule neither person wrote.
        val stale = client.post("/v1/automations/$id") {
            auth(me); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(UpdateAutomationRequest.serializer(), UpdateAutomationRequest(1, TriggerDto.TripArrives, emptyList(), ActionDto.RemindMe, 0)))
        }
        assertEquals(HttpStatusCode.Conflict, stale.status)
        assertEquals(AutomationReasons.STALE_EDIT, stale.errorReason())
    }

    @Test
    fun `enabling is not an edit, so the version does not move`() = TestInfra.app(backend) {
        val me = signIn(client, "me")
        val id = UUID.randomUUID().toString()
        client.create(me, id)
        val toggled = client.post("/v1/automations/$id/enabled") {
            auth(me); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(SetAutomationEnabledRequest.serializer(), SetAutomationEnabledRequest(false)))
        }
        assertEquals(HttpStatusCode.OK, toggled.status, toggled.bodyAsText())
        val dto = toggled.parse(AutomationResponseBody.serializer()).automation
        assertFalse(dto.enabled)
        // If disabling bumped the version, executions already recorded would stop counting and a fact
        // already acted on could be acted on again.
        assertEquals(1, dto.version)
    }

    @Test
    fun `somebody else's rule reads as absent, not forbidden`() = TestInfra.app(backend) {
        val me = signIn(client, "me")
        val you = signIn(client, "you")
        val id = UUID.randomUUID().toString()
        client.create(me, id)

        // A 403 on a guessed id would confirm the rule exists and whose it is.
        assertEquals(HttpStatusCode.NotFound, client.delete("/v1/automations/$id") { auth(you) }.status)
        assertEquals(
            HttpStatusCode.NotFound,
            client.post("/v1/automations/$id/enabled") {
                auth(you); contentType(ContentType.Application.Json)
                setBody(json.encodeToString(SetAutomationEnabledRequest.serializer(), SetAutomationEnabledRequest(false)))
            }.status
        )
        // And the rule is untouched.
        assertTrue(client.get("/v1/automations") { auth(me) }.parse(AutomationsResponse.serializer()).automations.single().enabled)
    }

    @Test
    fun `a circle member sees the circle's rules, and a stranger does not`() = TestInfra.app(backend) {
        val me = signIn(client, "me")
        val you = signIn(client, "you")
        val stranger = signIn(client, "stranger")
        val circle = client.family(me, you)
        client.create(me, circleId = circle, action = ActionDto.NotifyCircle)

        // A member who cannot see the circle's rules cannot understand why their phone buzzed.
        assertEquals(1, client.get("/v1/circles/$circle/automations") { auth(you) }.parse(AutomationsResponse.serializer()).automations.size)
        assertEquals(HttpStatusCode.Forbidden, client.get("/v1/circles/$circle/automations") { auth(stranger) }.status)
    }

    @Test
    fun `a person cannot hold more rules than the limit`() = TestInfra.app(backend) {
        val me = signIn(client, "me")
        repeat(AutomationLimits.MAX_PER_OWNER) { assertEquals(HttpStatusCode.Created, client.create(me).status) }
        val extra = client.create(me)
        assertEquals(HttpStatusCode.BadRequest, extra.status)
        assertEquals(AutomationReasons.TOO_MANY, extra.errorReason())
    }

    // ---- the pipeline ----------------------------------------------------------------------------

    @Test
    fun `a matching fact runs the rule exactly once, however many times it arrives`() = TestInfra.app(backend) {
        val me = signIn(client, "me")
        val id = UUID.randomUUID().toString()
        client.create(me, id)
        val f = fact(me.accountId)

        automations.onFact(f)
        automations.onFact(f)
        automations.onFact(f)
        // The primary key on (rule, version, fact) is the guarantee. A retry, a redelivered push and
        // two instances of the pass cannot produce two actions, because the database refuses the row.
        assertEquals(1, performed.size)
    }

    @Test
    fun `a fact about somebody else does not run my rule`() = TestInfra.app(backend) {
        val me = signIn(client, "me")
        val you = signIn(client, "you")
        client.create(me)
        automations.onFact(fact(you.accountId))
        assertTrue(performed.isEmpty())
    }

    @Test
    fun `a disabled rule does nothing, and re-enabling restores it`() = TestInfra.app(backend) {
        val me = signIn(client, "me")
        val id = UUID.randomUUID().toString()
        client.create(me, id)
        fun setEnabled(on: Boolean) = runBlocking {
            automations.setEnabled(UUID.fromString(me.accountId), id, on)
        }

        setEnabled(false)
        automations.onFact(fact(me.accountId))
        assertTrue(performed.isEmpty())

        setEnabled(true)
        automations.onFact(fact(me.accountId))
        assertEquals(1, performed.size)
    }

    @Test
    fun `a skip is recorded, so there is an answer to why nothing happened`() = TestInfra.app(backend) {
        val me = signIn(client, "me")
        val id = UUID.randomUUID().toString()
        client.create(me, id, trigger = TriggerDto.EntersPlace("p_home"))
        // The right kind of fact about the wrong place.
        automations.onFact(fact(me.accountId, kind = FactKind.PlaceEntered, reference = "p_office"))
        assertTrue(performed.isEmpty())

        val history = client.get("/v1/automations/$id/executions") { auth(me) }.parse(AutomationExecutionsResponse.serializer())
        assertEquals(1, history.executions.size)
        assertEquals("TriggerMismatch", history.executions.single().outcome)
    }

    @Test
    fun `a cooldown suppresses a second firing and is recorded as such`() = TestInfra.app(backend) {
        val me = signIn(client, "me")
        val id = UUID.randomUUID().toString()
        client.create(me, id, cooldownSeconds = 600)

        automations.onFact(fact(me.accountId))
        assertEquals(1, performed.size)
        clock.advance(60)
        automations.onFact(fact(me.accountId))
        assertEquals(1, performed.size)

        val outcomes = client.get("/v1/automations/$id/executions") { auth(me) }.parse(AutomationExecutionsResponse.serializer()).executions.map { it.outcome }
        assertTrue(outcomes.contains("CoolingDown"), outcomes.toString())

        // And it expires.
        clock.advance(600)
        automations.onFact(fact(me.accountId))
        assertEquals(2, performed.size)
    }

    @Test
    fun `a chain terminates and the depth is recorded`() = TestInfra.app(backend) {
        val me = signIn(client, "me")
        val id = UUID.randomUUID().toString()
        client.create(me, id)
        val tooDeep = fact(me.accountId).copy(depth = ActivityFact.MAX_DEPTH)
        automations.onFact(tooDeep)
        assertTrue(performed.isEmpty())
        val record = client.get("/v1/automations/$id/executions") { auth(me) }.parse(AutomationExecutionsResponse.serializer()).executions.single()
        assertEquals("TooDeep", record.outcome)
        assertEquals(ActivityFact.MAX_DEPTH, record.depth)
    }

    // ---- authorization at execution, which is the whole point -------------------------------------

    @Test
    fun `a rule whose authorization is revoked fails honestly, and is recorded as denied`() = TestInfra.app(backend) {
        // This is decision 10 proven end to end, and it is the test the two-device gate mirrors.
        val me = signIn(client, "me")
        val you = signIn(client, "you")
        val circle = client.family(me, you)
        val id = UUID.randomUUID().toString()
        // The rule belongs to `you`, not to `me`: `me` created the circle and so is its owner, and an
        // owner cannot leave without transferring first. The departing member has to be a member.
        assertEquals(
            HttpStatusCode.Created,
            client.create(you, id, circleId = circle, action = ActionDto.Announce("On my way")).status
        )

        automations.onFact(fact(you.accountId, circleId = circle))
        assertEquals(1, performed.size, "the rule did not fire while it was authorized")

        // Now they leave, and the trigger fires again.
        assertEquals(HttpStatusCode.OK, client.post("/v1/circles/$circle/leave") { auth(you); headers.append("Idempotency-Key", UUID.randomUUID().toString()) }.status)
        automations.onFact(fact(you.accountId, circleId = circle))

        // It must not have acted. That is the property, and it holds whichever way the server stops
        // it.
        assertEquals(1, performed.size, "a rule acted after its authorization was gone")

        // *How* it is stopped changed at Checkpoint H, and the change is the honest one. Until the
        // leave route called `onMembershipEnded`, the rule stayed **enabled** and each later fact was
        // recorded against it as `Denied` — so this test passed while a person's rule list showed a
        // rule that was on and could never fire again. Now leaving disables it (§53, disabled rather
        // than deleted), a disabled rule is not a candidate, and nothing further is recorded.
        //
        // So the assertion is on what a person can actually see: the rule is off, it is still there,
        // and the history stops at the run that was authorized.
        val mine = client.get("/v1/automations") { auth(you) }.bodyAsText()
        assertTrue(mine.contains(id), "the rule was deleted rather than disabled: $mine")
        assertFalse(mine.contains("\"enabled\":true"), "a rule stayed enabled in a circle its owner had left: $mine")
        val outcomes = client.get("/v1/automations/$id/executions") { auth(you) }.parse(AutomationExecutionsResponse.serializer()).executions.map { it.outcome }
        assertEquals(listOf(AutomationOutcomes.EXECUTED), outcomes, "the history gained a record after the rule was switched off")
    }

    @Test
    fun `a rule cannot be created in a circle the author is not in`() = TestInfra.app(backend) {
        val me = signIn(client, "me")
        val stranger = signIn(client, "stranger")
        val circle = client.family(me)
        val r = client.create(stranger, circleId = circle, action = ActionDto.NotifyCircle)
        assertEquals(HttpStatusCode.Forbidden, r.status)
    }

    @Test
    fun `a departing member's rules in that circle are disabled, not deleted`() = TestInfra.app(backend) {
        val me = signIn(client, "me")
        val you = signIn(client, "you")
        val circle = client.family(me, you)
        val id = UUID.randomUUID().toString()
        client.create(you, id, circleId = circle, action = ActionDto.NotifyCircle)

        val disabled = automations.onMembershipEnded(UUID.fromString(circle), UUID.fromString(you.accountId))
        assertEquals(listOf(UUID.fromString(id)), disabled)
        // Disabled rather than deleted: somebody who comes back should find their rules where they
        // left them, and a rule about somebody who left should stop acting rather than vanish.
        val still = client.get("/v1/automations") { auth(you) }.parse(AutomationsResponse.serializer()).automations.single()
        assertFalse(still.enabled)
    }

    // ---- scheduling and retention ------------------------------------------------------------------

    @Test
    fun `a time rule is scheduled, and the sweep finds it only when it is due`() = TestInfra.app(backend) {
        val me = signIn(client, "me")
        val id = UUID.randomUUID().toString()
        val atNoon = TriggerDto.AtTime("12:00", listOf("MONDAY", "TUESDAY", "WEDNESDAY", "THURSDAY", "FRIDAY", "SATURDAY", "SUNDAY"), "UTC")
        assertEquals(HttpStatusCode.Created, client.create(me, id, trigger = atNoon).status)

        val next = backend.db.read { tx -> AutomationStore.get(tx, UUID.fromString(id))!!.nextEvaluationAt }
        assertNotNull(next, "a time rule was not scheduled, so the sweep would never find it")

        // Not due yet.
        assertEquals(0, automations.runDue())
        assertTrue(performed.isEmpty())

        // Due.
        clock.set(next!!.plusSeconds(1))
        assertEquals(1, automations.runDue())
        assertEquals(1, performed.size)
        // And rescheduled, so it does not sit due forever.
        val after = backend.db.read { tx -> AutomationStore.get(tx, UUID.fromString(id))!!.nextEvaluationAt }
        assertTrue(after!!.isAfter(next), "a fired time rule was not rescheduled")
    }

    @Test
    fun `a reactive rule is never scheduled, so the sweep ignores it entirely`() = TestInfra.app(backend) {
        val me = signIn(client, "me")
        val id = UUID.randomUUID().toString()
        client.create(me, id)
        // The partial index is only worth having if reactive rules stay out of it.
        assertEquals(null, backend.db.read { tx -> AutomationStore.get(tx, UUID.fromString(id))!!.nextEvaluationAt })
    }

    @Test
    fun `execution records age out`() = TestInfra.app(backend) {
        val me = signIn(client, "me")
        val id = UUID.randomUUID().toString()
        client.create(me, id)
        automations.onFact(fact(me.accountId))
        assertEquals(1, client.get("/v1/automations/$id/executions") { auth(me) }.parse(AutomationExecutionsResponse.serializer()).executions.size)

        clock.advance(java.time.Duration.ofDays(AutomationLimits.EXECUTION_RETENTION_DAYS + 1).seconds)
        automations.runUpkeep(java.time.Duration.ofDays(AutomationLimits.EXECUTION_RETENTION_DAYS))
        // Read from the database rather than over HTTP: advancing the clock thirty days expires the
        // access token, so the request would 401 and the test would pass for the wrong reason — the
        // Phase 16 lesson about clock jumps and sessions.
        assertEquals(0L, backend.db.read { tx -> tx.queryOne("SELECT count(*) FROM automation_executions") { it.getLong(1) } })
    }

    @Test
    fun `deleting a rule takes its executions and its cooldown`() = TestInfra.app(backend) {
        val me = signIn(client, "me")
        val id = UUID.randomUUID().toString()
        client.create(me, id)
        automations.onFact(fact(me.accountId))
        assertEquals(HttpStatusCode.NoContent, client.delete("/v1/automations/$id") { auth(me) }.status)
        val left = backend.db.read { tx ->
            tx.queryOne("SELECT (SELECT count(*) FROM automation_executions) + (SELECT count(*) FROM automation_cooldowns) + (SELECT count(*) FROM automation_versions)") { it.getLong(1) }
        }
        assertEquals(0L, left)
    }

    @Test
    fun `deleting the account takes its rules`() = TestInfra.app(backend) {
        val me = signIn(client, "me")
        client.create(me)
        backend.db.transaction { tx -> tx.execute("DELETE FROM accounts WHERE id = ?", UUID.fromString(me.accountId)) }
        assertEquals(0L, backend.db.read { tx -> tx.queryOne("SELECT count(*) FROM automations") { it.getLong(1) } })
    }

    // ---- privacy -----------------------------------------------------------------------------------

    @Test
    fun `a printed row is identifiers and shapes, never the rule`() {
        val row = AutomationRow(
            UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "entersPlace",
            """{"trigger":{"type":"entersPlace","placeId":"p_home"}}""", true, 1, 600, null,
            clock.instant(), clock.instant()
        )
        val text = row.toString()
        // A rule is a sentence about a family's habits, and a log line is where nobody is watching
        // what accumulates.
        assertFalse(text.contains("p_home"), text)
        assertTrue(text.contains("trigger=entersPlace"), text)
    }

    @Test
    fun `no rule text reaches the execution record`() = TestInfra.app(backend) {
        val me = signIn(client, "me")
        val id = UUID.randomUUID().toString()
        client.create(me, id, trigger = TriggerDto.EntersPlace("p_home_secret"))
        automations.onFact(fact(me.accountId, kind = FactKind.PlaceEntered, reference = "p_home_secret"))
        val text = client.get("/v1/automations/$id/executions") { auth(me) }.bodyAsText()
        // The record names the rule, the version and the fact — not what the rule was about.
        assertFalse(text.contains("p_home_secret"), text)
        assertFalse(text.contains("entersPlace"), text)
    }

    // ---- safety: a rule may start a check-in, and nothing more (docs/adr/0048) -------------------

    /** The real executor, not the recording one above: these tests are about what actually happens. */
    private val real = AutomationService(
        backend.db, backend.outboxWriter, clock,
        com.cirava.backend.automation.BackendAutomationActions(backend.db, backend.planner, backend.messaging, backend.outboxWriter, clock, backend.safety)
    )

    private suspend fun sessionsOf(circle: String) = backend.db.read { tx ->
        com.cirava.backend.safety.SafetyStore.sessionsIn(tx, UUID.fromString(circle), 10)
    }

    @Test
    fun `a rule can start my own check-in, once, and never a second on top of one running`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val home = UUID.randomUUID().toString() // a saved place id, as the phone mints them
        val created = client.create(ana, circleId = family, action = ActionDto.StartCheckIn(minutes = 60, arriveAtPlaceId = home))
        assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())

        val f = fact(ana.accountId, circleId = family)
        real.onFact(f)
        real.onFact(f)
        val session = sessionsOf(family).single()
        assertEquals(com.cirava.app.domain.safety.SafetySessionState.Active, session.state)
        assertEquals(ana.accountId, session.subject.value)
        assertEquals(clock.instant().plusSeconds(3600), session.expectedUntil)
        assertEquals(com.cirava.app.domain.safety.SafetyWatch.ArrivingAtPlace(home), session.watching)

        // A second, different trigger while the first check-in runs: nothing stacks on it.
        real.onFact(fact(ana.accountId, circleId = family))
        assertEquals(1, sessionsOf(family).size)
        assertTrue(backend.db.read { tx -> com.cirava.backend.safety.SafetyStore.alertsIn(tx, UUID.fromString(family), 10) }.isEmpty(),
            "starting a check-in alarms nobody")
    }

    @Test
    fun `a check-in rule is only ever about its own author, in a circle`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        assertEquals(HttpStatusCode.BadRequest, client.create(ana, action = ActionDto.StartCheckIn(60)).status, "a personal rule has no audience")
        assertEquals(HttpStatusCode.BadRequest, client.create(ana, circleId = family, subjectId = ben.accountId, action = ActionDto.StartCheckIn(60)).status,
            "nobody can start a check-in for somebody else")
        assertEquals(HttpStatusCode.BadRequest, client.create(ana, circleId = family, action = ActionDto.StartCheckIn(1)).status, "inside every check-in's bounds")
    }
}
