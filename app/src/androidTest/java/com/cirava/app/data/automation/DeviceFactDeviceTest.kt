package com.cirava.app.data.automation

import androidx.test.platform.app.InstrumentationRegistry
import com.cirava.app.BuildConfig
import com.cirava.app.data.identity.BackendIdentityRepository
import com.cirava.app.data.identity.DeviceDescriptorProvider
import com.cirava.app.data.identity.KtorIdentityApi
import com.cirava.app.data.identity.SecureCredentialStore
import com.cirava.app.data.identity.StoredSession
import com.cirava.app.domain.activity.ActivityKind
import com.cirava.app.domain.activity.ActivityTransition
import com.cirava.app.domain.automation.AutomationAction
import com.cirava.app.domain.automation.AutomationDraft
import com.cirava.app.domain.automation.AutomationGateway
import com.cirava.app.domain.automation.AutomationSync
import com.cirava.app.domain.automation.AutomationTrigger
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AuthAttemptState
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.place.Place
import com.cirava.app.domain.place.PlaceId
import com.cirava.app.domain.place.PlaceScope
import com.cirava.app.domain.place.PlaceSource
import com.cirava.contract.v1.AutomationOutcomes
import com.cirava.contract.v1.DeviceDescriptor
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.util.Optional
import java.util.UUID

/**
 * The fact path on a real phone, with the real production classes.
 *
 * This is the evidence the ADR's UI invariant asks for before the five device-observed triggers may
 * be offered in the builder. "The producer exists in `src/main`" is not the same claim as "a fact
 * left a phone, crossed the network and ran a rule", and this project has been caught by exactly
 * that distance five times — `onFact`, `onMembershipEnded`, `onMemberLeft`, `publishGatheringFacts`
 * and `transitions` were all written, all tested, and all called by nothing.
 *
 * Nothing here is a double except the credential store. `BackendDeviceFactGateway`,
 * `DeviceFactPublisher`, `PlaceGeofence` and `BackendAutomationGateway` are the classes the app
 * ships, talking to the LAN backend over real HTTP.
 */
class DeviceFactDeviceTest {
    private val baseUrl = BuildConfig.BACKEND_BASE_URL.trim()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val http = KtorIdentityApi.defaultClient()
    private val clock: Clock = Clock.systemUTC()

    private class MemoryCredentials : SecureCredentialStore {
        private var value: StoredSession? = null
        override suspend fun read() = value
        override suspend fun write(stored: StoredSession) { value = stored }
        override suspend fun clear() { value = null }
    }

    private lateinit var scope: CoroutineScope
    private lateinit var identity: BackendIdentityRepository
    private lateinit var automations: AutomationGateway
    private lateinit var facts: DeviceFactGateway
    // Not `lateinit`: `AccountId` is a value class, and Kotlin refuses lateinit on one.
    private var account: AccountId? = null
    private val me: AccountId get() = account!!

    @Before
    fun signIn() {
        assumeTrue("CIRAVA_BACKEND_BASE_URL is not configured on this build", baseUrl.isNotEmpty())
        com.cirava.app.testing.RequireMailSink.orFail(http, baseUrl)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val email = "device-fact-${System.currentTimeMillis()}@example.com"
        identity = BackendIdentityRepository(
            MemoryCredentials(), clock, scope, Optional.of(KtorIdentityApi(baseUrl)),
            object : DeviceDescriptorProvider { override fun describe(deviceId: String) = DeviceDescriptor(deviceId, "Xiaomi (facts)", "android", "test") }
        )
        automations = BackendAutomationGateway(baseUrl, identity)
        facts = BackendDeviceFactGateway(baseUrl, identity)
        runBlocking {
            assertTrue(identity.startEmailSignIn(email) is AuthAttemptState.AwaitingCode)
            assertEquals(AuthAttemptState.Idle, identity.verifyEmailCode(lastCode(email)))
            account = (identity.sessionState.value as SessionState.Authenticated).session.accountId
        }
    }

    private suspend fun lastCode(email: String): String {
        val body = http.get("$baseUrl/v1/_local/mail?to=$email").bodyAsText()
        val text = Json.parseToJsonElement(body).jsonArray.last().jsonObject["text"]!!.jsonPrimitive.content
        return Regex("code is (\\d{6})").find(text)!!.groupValues[1]
    }

    private suspend fun ruleFor(trigger: AutomationTrigger): String {
        val id = UUID.randomUUID().toString()
        val created = automations.create(id, AutomationDraft(null, null, trigger, emptyList(), AutomationAction.RemindMe, 0))
        assertTrue("the rule was created: $created", created is AutomationSync.Ok)
        return id
    }

    private suspend fun outcomes(ruleId: String): List<String> =
        when (val r = automations.executions(ruleId)) {
            is AutomationSync.Ok -> r.value.map { it.outcome }
            else -> error("could not read the rule's history: $r")
        }

    // ---- activity: StartsDriving / StopsDriving / BecomesActivity ---------------------------------

    @Test
    fun aDrivingTransitionLeavesThisPhoneAndRunsARuleOnTheServer(): Unit = runBlocking {
        val rule = ruleFor(AutomationTrigger.StartsDriving)

        // The real publisher, fed the real classifier's output shape. Before this existed the
        // transition was computed, exposed, and collected by nobody.
        val publisher = DeviceFactPublisher(identity, facts, scope)
        val transitions = kotlinx.coroutines.flow.MutableSharedFlow<ActivityTransition>(replay = 1)
        val places = kotlinx.coroutines.flow.MutableSharedFlow<PlaceTransition>(replay = 1)
        publisher.start(transitions, places)

        transitions.emit(ActivityTransition(from = ActivityKind.Stationary, to = ActivityKind.Driving, at = Instant.now()))

        val ran = withTimeoutOrNull(30_000) {
            while (!outcomes(rule).contains(AutomationOutcomes.EXECUTED)) kotlinx.coroutines.delay(500)
            true
        }
        assertTrue("the rule's server-side history records that it ran: ${outcomes(rule)}", ran == true)
        publisher.stop()
    }

    @Test
    fun leavingDrivingAlsoRunsAStopsDrivingRule(): Unit = runBlocking {
        val rule = ruleFor(AutomationTrigger.StopsDriving)
        val publisher = DeviceFactPublisher(identity, facts, scope)
        val transitions = kotlinx.coroutines.flow.MutableSharedFlow<ActivityTransition>(replay = 1)
        publisher.start(transitions, kotlinx.coroutines.flow.MutableSharedFlow())

        // One transition, two sentences: "started walking" and "stopped driving". The publisher sends
        // both, with distinct fact ids, or a rule author would have to enumerate every state a person
        // might stop into.
        transitions.emit(ActivityTransition(from = ActivityKind.Driving, to = ActivityKind.Walking, at = Instant.now()))

        val ran = withTimeoutOrNull(30_000) {
            while (!outcomes(rule).contains(AutomationOutcomes.EXECUTED)) kotlinx.coroutines.delay(500)
            true
        }
        assertTrue("stopping driving ran its own rule: ${outcomes(rule)}", ran == true)
        publisher.stop()
    }

    // ---- places: EntersPlace / LeavesPlace --------------------------------------------------------

    @Test
    fun arrivingAtASavedPlaceRunsAPlaceRule(): Unit = runBlocking {
        val placeId = UUID.randomUUID().toString()
        val rule = ruleFor(AutomationTrigger.EntersPlace(placeId))

        val publisher = DeviceFactPublisher(identity, facts, scope)
        val places = kotlinx.coroutines.flow.MutableSharedFlow<PlaceTransition>(replay = 1)
        publisher.start(kotlinx.coroutines.flow.MutableSharedFlow(), places)

        places.emit(PlaceTransition(placeId, PlaceTransition.Kind.Entered, Instant.now()))

        val ran = withTimeoutOrNull(30_000) {
            while (!outcomes(rule).contains(AutomationOutcomes.EXECUTED)) kotlinx.coroutines.delay(500)
            true
        }
        assertTrue("arriving ran the place rule: ${outcomes(rule)}", ran == true)
        publisher.stop()
    }

    /**
     * The evaluator and the publisher together, which is the combination that actually ships.
     *
     * Drives `PlaceGeofence` through a real arrival using a place this phone holds, then sends what
     * it concluded. The coordinate never leaves: what reaches the server is the place's id.
     */
    @Test
    fun theGeofenceEvaluatorProducesACrossingThatRunsARule(): Unit = runBlocking {
        val home = Coordinate(51.5074, -0.1278)
        val place = Place(
            id = PlaceId(UUID.randomUUID().toString()), owner = me, scope = PlaceScope.Private, name = "Home",
            coordinate = home, address = null, source = PlaceSource.UserCreated,
            createdAt = Instant.now(), updatedAt = Instant.now()
        )
        val rule = ruleFor(AutomationTrigger.EntersPlace(place.id.value))

        // Outside, then inside: the first step adopts a state silently, the second is the arrival.
        val away = com.cirava.app.domain.place.PlaceGeofence.step(
            listOf(place), Coordinate(home.latitude + 0.01, home.longitude), 10f, Instant.now(), emptyMap()
        )
        val arrived = com.cirava.app.domain.place.PlaceGeofence.step(
            listOf(place), home, 10f, Instant.now(), away.occupancy
        )
        assertEquals("the evaluator saw exactly one arrival", 1, arrived.transitions.size)

        val publisher = DeviceFactPublisher(identity, facts, scope)
        val places = kotlinx.coroutines.flow.MutableSharedFlow<PlaceTransition>(replay = 1)
        publisher.start(kotlinx.coroutines.flow.MutableSharedFlow(), places)
        val crossing = arrived.transitions.single()
        places.emit(PlaceTransition(crossing.placeId.value, PlaceTransition.Kind.Entered, crossing.at))

        val ran = withTimeoutOrNull(30_000) {
            while (!outcomes(rule).contains(AutomationOutcomes.EXECUTED)) kotlinx.coroutines.delay(500)
            true
        }
        assertTrue("the evaluator's own crossing ran the rule: ${outcomes(rule)}", ran == true)
        publisher.stop()
    }

    // ---- what a device may not do -----------------------------------------------------------------

    @Test
    fun thisPhoneCannotPublishAFactTheServerProduces(): Unit = runBlocking {
        // The allowlist, exercised through the real gateway rather than by reading the branch. A
        // phone that could post TripArrived could tell somebody else's rule that a journey ended.
        val forged = com.cirava.app.domain.activity.ActivityFact(
            factId = UUID.randomUUID().toString(),
            kind = com.cirava.app.domain.activity.FactKind.TripArrived,
            subject = me, circleId = null, at = Instant.now(), referenceId = UUID.randomUUID().toString()
        )
        val result = facts.publish(forged)
        assertTrue("the server refused it: $result", result is DeviceFactGateway.Result.Refused)
        assertTrue(
            "and refused it as forbidden, not as a server error: $result",
            (result as DeviceFactGateway.Result.Refused).reason.contains("403")
        )
    }
}
