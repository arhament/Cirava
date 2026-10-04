package com.cirava.backend.automation

import com.cirava.app.domain.activity.ActivityFact
import com.cirava.app.domain.activity.FactKind
import com.cirava.app.domain.automation.Automation
import com.cirava.backend.Backend
import com.cirava.backend.notifications.LocalSinkEmailProvider
import com.cirava.backend.planner.PlannerService
import com.cirava.backend.testing.IdentityClient
import com.cirava.backend.testing.IdentityClient.auth
import com.cirava.backend.testing.IdentityClient.parse
import com.cirava.backend.testing.MutableClock
import com.cirava.backend.testing.TestInfra
import com.cirava.backend.trips.TripService
import com.cirava.contract.v1.ActionDto
import com.cirava.contract.v1.CircleMutationResponse
import com.cirava.contract.v1.CreateAutomationRequest
import com.cirava.contract.v1.CreateCircleRequest
import com.cirava.contract.v1.CreateGatheringRequest
import com.cirava.contract.v1.CreateInvitationRequest
import com.cirava.contract.v1.ConditionDto
import com.cirava.contract.v1.CreateInvitationResponse
import com.cirava.contract.v1.GatheringVisibilities
import com.cirava.contract.v1.InvitationTokenRequest
import com.cirava.contract.v1.SessionGrant
import com.cirava.contract.v1.StartTripRequest
import com.cirava.contract.v1.TriggerDto
import com.cirava.contract.v1.TripEtaSources
import com.cirava.contract.v1.TripStates
import com.cirava.contract.v1.UpdateTripRequest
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
import kotlinx.coroutines.delay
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
 * Where a real event becomes an automation fact (docs/adr/0046).
 *
 * Checkpoint F built the engine and nothing fed it: outside the tests, the only caller of `onFact`
 * was the scheduled pass, so every reactive rule was one that could be written, saved, shown as
 * enabled, and never fire. These tests cover the seam that closes that, and the properties that make
 * it safe rather than merely connected:
 *
 * - a fact is emitted **after** the transaction, so a rolled-back cancellation tells nobody;
 * - a fact reaches only the people the gathering concerns, so a surprise party stays a surprise;
 * - a fact carries how long until the thing happens, so each rule's own lead decides;
 * - the scan is read-only, so it cannot eat somebody's reminder;
 * - and a refused call emits nothing at all.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AutomationFactSourcesTest {

    private val sink = LocalSinkEmailProvider()
    private val clock = MutableClock()
    private val backend: Backend = TestInfra.backend(clock, email = sink)
    private val json = IdentityClient.json

    /** Every fact, with the lead it was emitted with. */
    private val recorded = mutableListOf<Pair<ActivityFact, Duration?>>()
    private val recorder = object : AutomationFacts {
        override suspend fun publish(fact: ActivityFact, untilSubject: Duration?) {
            recorded += fact to untilSubject
        }
    }

    /** Separate instances over the same database, so the facts can be observed rather than inferred. */
    private val planner = PlannerService(backend.db, clock, facts = recorder)
    private val trips = TripService(backend.db, clock, facts = recorder)

    @BeforeEach
    fun clean() {
        runBlocking { TestInfra.clear(backend.db) }
        TestInfra.clearRedis()
        sink.clear()
        recorded.clear()
    }

    @AfterAll
    fun close() = backend.close()

    private fun HttpRequestBuilder.idempotent() = header("Idempotency-Key", UUID.randomUUID().toString())

    private suspend fun <T> HttpClient.mutate(path: String, grant: SessionGrant, serializer: KSerializer<T>? = null, body: T? = null): HttpResponse =
        post(path) {
            auth(grant); idempotent(); contentType(ContentType.Application.Json)
            setBody(if (serializer != null && body != null) json.encodeToString(serializer, body) else "{}")
        }

    private suspend fun signIn(client: HttpClient, name: String) =
        IdentityClient.signIn(client, sink, "$name@example.com", IdentityClient.device("device-fact-$name-1", name)).session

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

    private suspend fun HttpClient.gathering(
        host: SessionGrant,
        circle: String,
        startsIn: Long = 3_600,
        visibility: String = GatheringVisibilities.CIRCLE,
        invite: List<String> = emptyList()
    ): String {
        val id = UUID.randomUUID().toString()
        val created = post("/v1/circles/$circle/gatherings") {
            auth(host); contentType(ContentType.Application.Json)
            setBody(
                json.encodeToString(
                    CreateGatheringRequest.serializer(),
                    CreateGatheringRequest(
                        gatheringId = id, title = "Dinner", startsAt = clock.instant().plusSeconds(startsIn),
                        endsAt = clock.instant().plusSeconds(startsIn + 7_200), zone = "Europe/London",
                        venue = null, recurrence = null, visibility = visibility, invite = invite
                    )
                )
            )
        }
        assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
        return id
    }

    private fun factsOf(kind: FactKind) = recorded.filter { it.first.kind == kind }
    private fun subjectsOf(kind: FactKind) = factsOf(kind).map { it.first.subject.value }.toSet()

    // ---- gatherings ------------------------------------------------------------------------------

    @Test
    fun `cancelling a gathering tells everyone it concerns, once each, with the gathering as the reference`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val id = client.gathering(ana, family)

        planner.cancelGathering(UUID.fromString(ana.accountId), UUID.fromString(id))

        val cancelled = factsOf(FactKind.GatheringCancelled)
        assertEquals(setOf(ana.accountId, ben.accountId), subjectsOf(FactKind.GatheringCancelled))
        cancelled.forEach { (fact, lead) ->
            assertEquals(id, fact.referenceId)
            assertEquals(family, fact.circleId?.value)
            // A cancellation has no lead: it already happened.
            assertNull(lead)
        }
        // One id per person, not one for the event.
        //
        // This assertion used to require a single shared id, and that encoded a bug the two-device
        // gate found: a circle rule is a candidate for every member's fact and skips the ones that
        // are not about its own subject, so with a shared id the first arrival recorded
        // `WrongSubject` under the execution key and the rule's own fact was then refused as already
        // executed. The rule never ran and its history blamed the subject.
        val ids = cancelled.map { it.first.factId }
        assertEquals(ids.size, ids.toSet().size, "two recipients shared one fact id: $ids")
        // Still the occurrence rather than the moment, so a retried cancel produces the same ids and
        // the execution key — not a memory of having checked — is what makes it idempotent.
        cancelled.forEach { (fact, _) -> assertTrue(fact.factId.endsWith(fact.subject.value), fact.factId) }
    }

    @Test
    fun `a surprise party does not emit a fact to the person it is for`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val ben = signIn(client, "ben")
        val cat = signIn(client, "cat")
        val family = client.family(ana, ben, cat)
        // Invite-only: Ana is planning something for Cat, and Cat must not learn of it — including
        // through an automation fact, which is the newest way there is to leak it.
        val id = client.gathering(ana, family, visibility = GatheringVisibilities.INVITED_ONLY, invite = listOf(ben.accountId))

        planner.cancelGathering(UUID.fromString(ana.accountId), UUID.fromString(id))

        val told = subjectsOf(FactKind.GatheringCancelled)
        assertTrue(ben.accountId in told, "$told")
        assertFalse(cat.accountId in told, "the guest of honour was told: $told")
    }

    @Test
    fun `a cancel that is refused emits nothing`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val id = client.gathering(ana, family)

        // Ben is a member, not the host. The refusal is the planner's; what matters here is that a
        // refused call does not announce an event that did not happen.
        planner.cancelGathering(UUID.fromString(ben.accountId), UUID.fromString(id))
        assertEquals(emptyList<Any>(), recorded)
    }

    @Test
    fun `a gathering starting soon carries how long until it starts, so each rule's own lead decides`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val family = client.family(ana)
        client.gathering(ana, family, startsIn = 1_800)

        planner.publishGatheringFacts()

        val soon = factsOf(FactKind.GatheringStartingSoon)
        assertEquals(1, soon.size, "$soon")
        // Half an hour, measured by the emitter. The engine compares it against what each rule asked
        // for, which is what lets one scan serve "thirty minutes before" and "a day before".
        assertEquals(Duration.ofSeconds(1_800), soon.single().second)
        assertEquals(family, soon.single().first.circleId?.value)
    }

    @Test
    fun `a gathering beyond the look-ahead is not scanned`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val family = client.family(ana)
        client.gathering(ana, family, startsIn = Duration.ofDays(3).seconds)

        planner.publishGatheringFacts()
        assertEquals(emptyList<Any>(), factsOf(FactKind.GatheringStartingSoon))
    }

    @Test
    fun `a gathering that has begun is reported once, and carries no lead`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val family = client.family(ana)
        client.gathering(ana, family, startsIn = 60)
        clock.advance(120)

        planner.publishGatheringFacts()

        val began = factsOf(FactKind.GatheringBegan)
        assertEquals(1, began.size, "$began")
        assertNull(began.single().second)
        // The fact id is the occurrence, not the pass, so the second pass produces the same id and the
        // execution key stops the rule running twice.
        recorded.clear()
        planner.publishGatheringFacts()
        assertEquals(began.single().first.factId, factsOf(FactKind.GatheringBegan).single().first.factId)
    }

    @Test
    fun `a cancelled gathering is not reported as starting soon`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val family = client.family(ana)
        val id = client.gathering(ana, family, startsIn = 1_800)
        planner.cancelGathering(UUID.fromString(ana.accountId), UUID.fromString(id))
        recorded.clear()

        planner.publishGatheringFacts()
        assertEquals(emptyList<Any>(), factsOf(FactKind.GatheringStartingSoon))
    }

    @Test
    fun `the scan is read-only, so it does not consume the reminder`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val family = client.family(ana)
        client.gathering(ana, family, startsIn = 1_800)

        planner.publishGatheringFacts()

        // The reminder query *claims* the gathering; an automation scan that had reused it would have
        // silently taken somebody's reminder away. This is the test that would have caught that.
        val due = planner.sendDueReminders()
        assertEquals(1, due.size, "the reminder was consumed by the fact scan")
    }

    // ---- the seam, end to end --------------------------------------------------------------------

    @Test
    fun `a rule with a gathering trigger actually fires when the host cancels`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val family = client.family(ana)

        val performed = mutableListOf<String>()
        val bus = FactBus()
        val engine = AutomationService(
            backend.db, backend.outboxWriter, clock,
            object : AutomationActions {
                override suspend fun perform(rule: Automation, fact: ActivityFact) {
                    performed += "${rule.id.value}:${fact.kind}"
                }
            }
        )
        bus.connect(engine)
        val wired = PlannerService(backend.db, clock, facts = bus)

        val rule = client.mutate(
            "/v1/automations", ana, CreateAutomationRequest.serializer(),
            CreateAutomationRequest(
                automationId = UUID.randomUUID().toString(), circleId = family,
                trigger = TriggerDto.GatheringCancelled, conditions = emptyList(),
                action = ActionDto.NotifyCircle, cooldownSeconds = 0L
            )
        )
        assertEquals(HttpStatusCode.Created, rule.status, rule.bodyAsText())

        val id = client.gathering(ana, family)
        wired.cancelGathering(UUID.fromString(ana.accountId), UUID.fromString(id))

        // The whole point of the seam: before it existed this rule could be written, saved, shown as
        // enabled, and never once fire.
        assertEquals(1, performed.size, "the rule did not fire: $performed")
        assertTrue(performed.single().endsWith(FactKind.GatheringCancelled.name), performed.single())
    }

    // ---- trips -----------------------------------------------------------------------------------

    @Test
    fun `starting a trip emits one fact per circle it is shared with`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val ben = signIn(client, "ben")
        val family = client.family(ana, ben)

        trips.start(
            UUID.fromString(ana.accountId),
            StartTripRequest(
                tripId = UUID.randomUUID().toString(), destinationLabel = "The clinic",
                startedAt = clock.instant(), shareWith = listOf(family)
            )
        )

        val started = factsOf(FactKind.TripStarted)
        assertEquals(1, started.size, "$started")
        assertEquals(family, started.single().first.circleId?.value)
        // The subject is the traveller, always: a trip is theirs even when a circle can see it.
        assertEquals(ana.accountId, started.single().first.subject.value)
    }

    @Test
    fun `a trip shared with nobody still emits a fact, with no circle`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")

        trips.start(
            UUID.fromString(ana.accountId),
            StartTripRequest(
                tripId = UUID.randomUUID().toString(), destinationLabel = "Home",
                startedAt = clock.instant(), shareWith = emptyList()
            )
        )

        // A rule about my own journey needs no audience, and a fact with no circle is exactly what
        // candidate selection looks for when matching a personal rule.
        assertEquals(1, factsOf(FactKind.TripStarted).size)
        assertNull(factsOf(FactKind.TripStarted).single().first.circleId)
    }

    @Test
    fun `a progress report with no remaining time emits no approach, because the threshold could not be measured`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val tripId = UUID.randomUUID().toString()
        trips.start(
            UUID.fromString(ana.accountId),
            StartTripRequest(tripId = tripId, destinationLabel = "Home", startedAt = clock.instant())
        )
        recorded.clear()

        trips.update(
            UUID.fromString(ana.accountId), tripId,
            UpdateTripRequest(state = TripStates.ACTIVE, updatedAt = clock.instant(), etaAt = null, etaSource = null, etaComputedAt = null)
        )
        assertEquals(emptyList<Any>(), factsOf(FactKind.TripApproaching))
    }

    @Test
    fun `an approach carries the remaining time, and arriving and completing are different moments`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val tripId = UUID.randomUUID().toString()
        trips.start(
            UUID.fromString(ana.accountId),
            StartTripRequest(tripId = tripId, destinationLabel = "Home", startedAt = clock.instant())
        )
        recorded.clear()

        trips.update(
            UUID.fromString(ana.accountId), tripId,
            UpdateTripRequest(
                state = TripStates.ACTIVE, updatedAt = clock.instant(), etaAt = clock.instant().plusSeconds(600),
                etaSource = TripEtaSources.LIVE_ROUTE, etaComputedAt = clock.instant(), remainingSeconds = 600
            )
        )
        assertEquals(Duration.ofSeconds(600), factsOf(FactKind.TripApproaching).single().second)

        recorded.clear()
        trips.update(
            UUID.fromString(ana.accountId), tripId,
            UpdateTripRequest(
                state = TripStates.ARRIVING, updatedAt = clock.instant().plusSeconds(60),
                etaAt = clock.instant().plusSeconds(120), etaSource = TripEtaSources.LIVE_ROUTE,
                etaComputedAt = clock.instant().plusSeconds(60), remainingSeconds = 60
            )
        )
        assertEquals(1, factsOf(FactKind.TripArrived).size, "$recorded")
        assertEquals(emptyList<Any>(), factsOf(FactKind.TripCompleted))

        recorded.clear()
        trips.update(
            UUID.fromString(ana.accountId), tripId,
            UpdateTripRequest(state = TripStates.COMPLETED, updatedAt = clock.instant().plusSeconds(120))
        )
        // `Arriving` is arrival being confirmed and `Completed` is arrived. The state machine already
        // draws that line, so `TripArrives` and `TripCompletes` are not the same rule.
        assertEquals(1, factsOf(FactKind.TripCompleted).size, "$recorded")
    }

    @Test
    fun `a trip nobody could place emits nothing, because losing location is not arriving`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val tripId = UUID.randomUUID().toString()
        trips.start(
            UUID.fromString(ana.accountId),
            StartTripRequest(tripId = tripId, destinationLabel = "Home", startedAt = clock.instant())
        )
        recorded.clear()

        trips.update(
            UUID.fromString(ana.accountId), tripId,
            UpdateTripRequest(state = TripStates.ABANDONED, updatedAt = clock.instant().plusSeconds(60))
        )
        assertEquals(emptyList<Any>(), recorded)
    }

    @Test
    fun `an unconnected bus drops the fact rather than failing the thing that happened` () = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val family = client.family(ana)
        val id = client.gathering(ana, family)

        // The window between construction and wiring, and any deployment with no automation at all.
        // A gathering must still cancel.
        val unwired = PlannerService(backend.db, clock, facts = FactBus())
        val outcome = unwired.cancelGathering(UUID.fromString(ana.accountId), UUID.fromString(id))
        assertNotNull(outcome)
        assertEquals(emptyList<Any>(), recorded)
        val still = client.get("/v1/circles/$family/calendar?from=${clock.instant().minusSeconds(60)}&to=${clock.instant().plusSeconds(86_400)}") { auth(ana) }
        assertEquals(HttpStatusCode.OK, still.status, still.bodyAsText())
    }

    // ---- the observed activity condition ---------------------------------------------------------

    /** Writes a reading straight onto `latest_locations`, which is what the engine reads. */
    private suspend fun recordActivity(accountId: String, kind: String, at: java.time.Instant) {
        backend.db.transaction { tx ->
            com.cirava.backend.location.LocationStore.upsertLatest(
                tx,
                com.cirava.backend.location.LatestLocationRow(
                    accountId = UUID.fromString(accountId), deviceId = "device-fact-activity", deviceSeq = 1,
                    capturedAt = at, receivedAt = at,
                    coordinate = com.cirava.app.domain.location.Coordinate(31.5204, 74.3587),
                    accuracyMeters = 12f,
                    precision = com.cirava.app.domain.location.LocationPrecision.Precise,
                    source = com.cirava.app.domain.location.LocationSource.Gnss,
                    mocked = false, speedMps = null, bearingDegrees = null,
                    activity = kind, activityCertainty = "High", activityAt = at
                )
            )
        }
    }

    @Test
    fun `a while-driving condition holds when the server has a recent reading, and not otherwise`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val family = client.family(ana)

        val performed = mutableListOf<String>()
        val bus = FactBus()
        val engine = AutomationService(
            backend.db, backend.outboxWriter, clock,
            object : AutomationActions {
                override suspend fun perform(rule: Automation, fact: ActivityFact) { performed += rule.id.value }
            }
        )
        bus.connect(engine)
        val wired = PlannerService(backend.db, clock, facts = bus)

        val created = client.mutate(
            "/v1/automations", ana, CreateAutomationRequest.serializer(),
            CreateAutomationRequest(
                automationId = UUID.randomUUID().toString(), circleId = family,
                trigger = TriggerDto.GatheringCancelled,
                conditions = listOf(ConditionDto.IsActivity("Driving")),
                action = ActionDto.NotifyCircle, cooldownSeconds = 0L
            )
        )
        assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())

        // Nothing observed yet: the condition fails closed, which is the engine's rule for anything it
        // could not evaluate. Before this checkpoint that was the *only* outcome available, because
        // nothing ever filled the observation.
        val first = client.gathering(ana, family)
        wired.cancelGathering(UUID.fromString(ana.accountId), UUID.fromString(first))
        assertEquals(emptyList<String>(), performed)

        // A recent reading, and the same rule runs.
        recordActivity(ana.accountId, "Driving", clock.instant())
        val second = client.gathering(ana, family)
        wired.cancelGathering(UUID.fromString(ana.accountId), UUID.fromString(second))
        assertEquals(1, performed.size, "the condition never held: $performed")
    }

    @Test
    fun `an activity reading that has gone stale is treated as unobserved rather than as current`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val family = client.family(ana)

        val performed = mutableListOf<String>()
        val bus = FactBus()
        val engine = AutomationService(
            backend.db, backend.outboxWriter, clock,
            object : AutomationActions {
                override suspend fun perform(rule: Automation, fact: ActivityFact) { performed += rule.id.value }
            }
        )
        bus.connect(engine)
        val wired = PlannerService(backend.db, clock, facts = bus)

        client.mutate(
            "/v1/automations", ana, CreateAutomationRequest.serializer(),
            CreateAutomationRequest(
                automationId = UUID.randomUUID().toString(), circleId = family,
                trigger = TriggerDto.GatheringCancelled,
                conditions = listOf(ConditionDto.IsActivity("Driving")),
                action = ActionDto.NotifyCircle, cooldownSeconds = 0L
            )
        )

        recordActivity(ana.accountId, "Driving", clock.instant())
        // Everything that needs a session happens before the clock moves: a 30-minute jump expires
        // the access token, and a 401 here would look like a failure of the thing under test.
        val id = client.gathering(ana, family, startsIn = 7_200)

        // Far enough past the freshness bound that the phone has clearly stopped reporting. A rule
        // that fired here would be acting on what somebody was doing half an hour ago.
        clock.advance(1_800)
        wired.cancelGathering(UUID.fromString(ana.accountId), UUID.fromString(id))
        assertEquals(emptyList<String>(), performed)
    }

    @Test
    fun `leaving a circle disables the rules you had there, rather than leaving them listed as enabled`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val ben = signIn(client, "ben")
        val family = client.family(ana, ben)

        val ruleId = UUID.randomUUID().toString()
        val created = client.mutate(
            "/v1/automations", ben, CreateAutomationRequest.serializer(),
            CreateAutomationRequest(
                automationId = ruleId, circleId = family,
                trigger = TriggerDto.GatheringCancelled, conditions = emptyList(),
                action = ActionDto.NotifyCircle, cooldownSeconds = 0L
            )
        )
        assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
        assertTrue(client.get("/v1/automations") { auth(ben) }.bodyAsText().contains("\"enabled\":true"), "the rule was not enabled to begin with")

        client.mutate<Unit>("/v1/circles/$family/leave", ben)

        // `AutomationService.onMembershipEnded` and `PlannerService.onMemberLeft` were both written,
        // both tested and neither called. The visible consequence: a rule still listed as enabled
        // that could never fire, because every fact in that circle is about somebody else.
        val after = client.get("/v1/automations") { auth(ben) }.bodyAsText()
        assertFalse(after.contains("\"enabled\":true"), "a rule stayed enabled in a circle its owner had left: $after")
        // Disabled rather than deleted, so somebody who comes back finds it where they left it.
        assertTrue(after.contains(ruleId), "the rule was deleted rather than disabled: $after")
    }

    @Test
    fun `the five-minute maintenance pass is what actually emits the gathering facts`() {
        // The last instance of this phase's recurring defect, checked rather than assumed.
        // `publishGatheringFacts` is called from `Application.kt`'s maintenance block, and every other
        // test here calls it directly — so the wiring between the pass and the scan was the one link
        // nothing covered. Delete that line and this is what notices.
        //
        // Two app blocks, because the pass runs once on start-up and then sleeps for five minutes:
        // the first request of a block is what starts the application, so data created inside a block
        // is always too late for that block's own pass. The first block sets the rule and the
        // gathering up; the second starts a fresh application whose first pass sees them.
        val ruleId = UUID.randomUUID().toString()
        TestInfra.app(backend) {
            val ana = signIn(client, "ana")
            val family = client.family(ana)
            val created = client.mutate(
                "/v1/automations", ana, CreateAutomationRequest.serializer(),
                CreateAutomationRequest(
                    automationId = ruleId, circleId = family,
                    trigger = TriggerDto.GatheringSoon(1_800), conditions = emptyList(),
                    action = ActionDto.Announce("Leaving soon"), cooldownSeconds = 0L
                )
            )
            assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
            // Inside the rule's own half-hour lead, so the scan's measurement satisfies the threshold.
            client.gathering(ana, family, startsIn = 600)
        }

        TestInfra.app(backend) {
            client.get("/health/live")
            // A poll rather than a sleep, so a slow machine does not turn this into a flake.
            var executions = 0
            repeat(200) {
                executions = backend.db.read { tx ->
                    tx.queryOne("SELECT count(*) FROM automation_executions WHERE automation_id = ?::uuid", ruleId) { rs -> rs.getInt(1) } ?: 0
                }
                if (executions > 0) return@repeat
                delay(50)
            }
            assertTrue(executions > 0, "no execution row appeared: the maintenance pass did not emit the gathering facts")
        }
    }
}
