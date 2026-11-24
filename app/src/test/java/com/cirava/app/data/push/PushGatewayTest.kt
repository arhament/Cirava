package com.cirava.app.data.push

import com.cirava.app.core.text.raw
import com.cirava.app.core.text.UiText
import com.cirava.app.testing.en
import com.cirava.app.core.security.Secret
import com.cirava.app.data.circle.CircleSyncSource
import com.cirava.app.data.circle.CircleSyncState
import com.cirava.app.data.identity.ApiResult
import com.cirava.app.data.identity.SessionAccess
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AccountOutcome
import com.cirava.app.domain.identity.AuthAttemptState
import com.cirava.app.domain.identity.AuthenticationMethod
import com.cirava.app.domain.identity.DeviceId
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.Session
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.identity.UnavailableReason
import com.cirava.app.domain.notification.PushState
import com.cirava.app.domain.notification.PushWakeUp
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Optional

/**
 * The phone's push gateway over scripted collaborators (docs/adr/0036): registration
 * follows the session and the token, waits out an unreachable server, and says
 * honestly what it is; a wake-up becomes one refresh and is then announced.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PushGatewayTest {
    private val now = Instant.parse("2026-09-19T10:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val me = AccountId("11111111-1111-1111-1111-111111111111")
    private fun session(device: String = "d1") = Session(me, DeviceId(device), AuthenticationMethod.EmailCode, now, now.plusSeconds(3600))

    private class Identity(initial: SessionState) : IdentityRepository {
        val state = MutableStateFlow(initial)
        override val sessionState: StateFlow<SessionState> = state.asStateFlow()
        override suspend fun awaitSessionState() = state.value
        override suspend fun startEmailSignIn(email: String) = AuthAttemptState.Unavailable(UnavailableReason.NoBackend)
        override suspend fun verifyEmailCode(code: String) = AuthAttemptState.Unavailable(UnavailableReason.NoBackend)
        override suspend fun cancelSignIn() = Unit
        override suspend fun startPasskeySignIn() = com.cirava.app.domain.identity.PasskeyCeremonyStart.NotStarted(AuthAttemptState.Unavailable(UnavailableReason.NoBackend))
        override suspend fun completePasskeySignIn(challengeId: String, credentialJson: String) = AuthAttemptState.Unavailable(UnavailableReason.NoBackend)
        override suspend fun signOut() { state.value = SessionState.Unauthenticated }
    }

    private class Access : SessionAccess {
        var offline = false
        override suspend fun <T> withAccess(call: suspend (Secret) -> ApiResult<T>): AccountOutcome<T> {
            if (offline) return AccountOutcome.Offline
            return when (val r = call(Secret("access"))) {
                is ApiResult.Ok -> AccountOutcome.Ok(r.value)
                is ApiResult.Refused -> if (r.status == 401) AccountOutcome.SignedOut else AccountOutcome.Failed(r.message)
                is ApiResult.Unreachable -> AccountOutcome.Offline
            }
        }
    }

    private class Api : PushApi {
        val registered = mutableListOf<String>()
        var answer: ApiResult<Unit> = ApiResult.Ok(Unit)
        override suspend fun register(access: Secret, token: String): ApiResult<Unit> { registered += token; return answer }
        override suspend fun unregister(access: Secret): ApiResult<Unit> = ApiResult.Ok(Unit)
    }

    private class Tokens : PushTokenSource {
        override val token = MutableStateFlow<String?>(null)
        override val failure = MutableStateFlow<UiText?>(null)
        var started = 0
        override fun start() { started++ }
    }

    private class Sync : CircleSyncSource {
        var refreshes = 0
        var answer = true
        override val state: StateFlow<CircleSyncState> = MutableStateFlow(CircleSyncState.NeverSynced)
        override suspend fun refresh(): Boolean { refreshes++; return answer }
    }

    @Test
    fun `registration follows the session and the token, and re-registers when either changes`() = runTest(StandardTestDispatcher()) {
        val identity = Identity(SessionState.Unauthenticated)
        val api = Api(); val tokens = Tokens(); val access = Access()
        val gateway = PushGateway(identity, access, Optional.of(api), tokens, Sync(), clock, backgroundScope)
        gateway.start()
        testScheduler.runCurrent()
        assertEquals(1, tokens.started)
        assertEquals(PushState.SignedOut, gateway.state.value)

        identity.state.value = SessionState.Authenticated(session())
        testScheduler.runCurrent()
        assertEquals(PushState.AwaitingToken, gateway.state.value)
        assertTrue(api.registered.isEmpty())

        tokens.token.value = "fcm-token-1"
        testScheduler.runCurrent()
        assertEquals(PushState.Registered(now), gateway.state.value)
        assertEquals(listOf("fcm-token-1"), api.registered)

        // The platform rotates the token: registered again. A new session: registered again.
        tokens.token.value = "fcm-token-2"
        testScheduler.runCurrent()
        assertEquals(listOf("fcm-token-1", "fcm-token-2"), api.registered)
        identity.state.value = SessionState.Authenticated(session("d1-again"))
        testScheduler.runCurrent()
        assertEquals(listOf("fcm-token-1", "fcm-token-2", "fcm-token-2"), api.registered)

        identity.state.value = SessionState.Unauthenticated
        testScheduler.runCurrent()
        assertEquals(PushState.SignedOut, gateway.state.value)
    }

    @Test
    fun `an unreachable server is retried with backoff until it answers`() = runTest(StandardTestDispatcher()) {
        val identity = Identity(SessionState.Authenticated(session()))
        val api = Api(); val tokens = Tokens().apply { token.value = "fcm-token" }; val access = Access().apply { offline = true }
        val gateway = PushGateway(identity, access, Optional.of(api), tokens, Sync(), clock, backgroundScope)
        gateway.start()
        testScheduler.runCurrent()
        assertEquals(PushState.Registering, gateway.state.value)
        assertTrue("offline: the call never reaches the api", api.registered.isEmpty())
        testScheduler.advanceTimeBy(PushGateway.backoffMillis(0) + 1)
        assertEquals(PushState.Registering, gateway.state.value)
        access.offline = false
        testScheduler.advanceTimeBy(PushGateway.backoffMillis(1) + 1)
        assertEquals(PushState.Registered(now), gateway.state.value)
        assertEquals(listOf("fcm-token"), api.registered)
        assertEquals(5_000L, PushGateway.backoffMillis(0)); assertEquals(300_000L, PushGateway.backoffMillis(20))
    }

    @Test
    fun `a refusal, a platform failure and a missing backend are each reported as what they are`() = runTest(StandardTestDispatcher()) {
        val identity = Identity(SessionState.Authenticated(session()))
        val api = Api().apply { answer = ApiResult.Refused(400, "ValidationFailed", "platform must be fcm", "That push registration is not valid.", null) }
        val tokens = Tokens().apply { token.value = "fcm-token" }
        val gateway = PushGateway(identity, Access(), Optional.of(api), tokens, Sync(), clock, backgroundScope)
        gateway.start(); testScheduler.runCurrent()
        assertEquals(PushState.Unavailable(PushGateway.REFUSED), gateway.state.value)

        tokens.failure.value = "Google Play services couldn't provide a push address".raw()
        testScheduler.runCurrent()
        assertEquals(PushState.Unavailable("Google Play services couldn't provide a push address".raw()), gateway.state.value)

        val none = PushGateway(identity, Access(), Optional.empty(), Tokens(), Sync(), clock, backgroundScope)
        none.start(); testScheduler.runCurrent()
        assertEquals(PushState.Unavailable(PushGateway.NO_BACKEND), none.state.value)
        val noFirebase = NoPushTokenSource("This build has no push settings".raw())
        val unconfigured = PushGateway(identity, Access(), Optional.of(Api()), noFirebase, Sync(), clock, backgroundScope)
        unconfigured.start(); testScheduler.runCurrent()
        assertEquals(PushState.Unavailable("This build has no push settings".raw()), unconfigured.state.value)
    }

    @Test
    fun `a wake-up is one refresh, then announced, and a failed refresh is reported not thrown`() = runTest(StandardTestDispatcher()) {
        val sync = Sync()
        val gateway = PushGateway(Identity(SessionState.Authenticated(session())), Access(), Optional.of(Api()), Tokens(), sync, clock, backgroundScope)
        val heard = mutableListOf<PushWakeUp>()
        backgroundScope.launch { gateway.wakeUps.toList(heard) }
        testScheduler.runCurrent()
        val wakeUp = PushWakeUp("e1", "circle", "c1")
        assertTrue(gateway.deliver(wakeUp))
        sync.answer = false
        assertTrue(!gateway.deliver(wakeUp))
        testScheduler.runCurrent()
        assertEquals(2, sync.refreshes)
        assertEquals(listOf(wakeUp, wakeUp), heard)
    }

    /**
     * The process was started by the wake-up: the saved session has not been read yet, so the flow still
     * says nobody is signed in. Until 2026-11-24 the refresh and every listener took that at its word,
     * did nothing, and the notification never appeared.
     */
    private class ColdIdentity(private val stored: SessionState) : IdentityRepository by Identity(SessionState.Unauthenticated) {
        val state = MutableStateFlow<SessionState>(SessionState.Unauthenticated)
        override val sessionState: StateFlow<SessionState> = state.asStateFlow()
        override suspend fun awaitSessionState(): SessionState { kotlinx.coroutines.delay(150); state.value = stored; return stored }
    }

    @Test
    fun `a wake-up that starts the process waits for the saved session, then does its work before returning`() = runTest(StandardTestDispatcher()) {
        val identity = ColdIdentity(SessionState.Authenticated(session()))
        val sync = Sync()
        val gateway = PushGateway(identity, Access(), Optional.of(Api()), Tokens(), sync, clock, backgroundScope)
        val done = mutableListOf<String>()
        gateway.onWakeUp { w ->
            if (w.targetType == "safety") {
                assertTrue("the handler sees who is signed in", identity.sessionState.value is SessionState.Authenticated)
                kotlinx.coroutines.delay(2_000) // reading the alert over a slow network
                done += "safety:${w.targetId}"
            }
        }
        assertTrue(gateway.deliver(PushWakeUp("e1", "safety", "c1")))
        assertEquals("finished by the time the platform may stop the process", listOf("safety:c1"), done)
        assertEquals(1, sync.refreshes)
    }

    @Test
    fun `one piece of work failing never stops another, and a signed-out phone does nothing`() = runTest(StandardTestDispatcher()) {
        val identity = Identity(SessionState.Authenticated(session()))
        val sync = Sync()
        val gateway = PushGateway(identity, Access(), Optional.of(Api()), Tokens(), sync, clock, backgroundScope)
        val done = mutableListOf<String>()
        gateway.onWakeUp { throw IllegalStateException("broken") }
        gateway.onWakeUp { done += "worked" }
        gateway.deliver(PushWakeUp("e1", "circle", "c1"))
        assertEquals(listOf("worked"), done)

        identity.state.value = SessionState.Unauthenticated
        assertTrue(!gateway.deliver(PushWakeUp("e2", "circle", "c1")))
        assertEquals(listOf("worked"), done)
        assertEquals(1, sync.refreshes)
    }

    @Test
    fun `a call rings without waiting for a circle refresh, and a slow refresh never eats the alert's time`() = runTest(StandardTestDispatcher()) {
        val sync = object : CircleSyncSource {
            var asked = 0
            override val state: StateFlow<CircleSyncState> = MutableStateFlow(CircleSyncState.NeverSynced)
            override suspend fun refresh(): Boolean { asked++; kotlinx.coroutines.delay(60_000); return true }
        }
        val gateway = PushGateway(Identity(SessionState.Authenticated(session())), Access(), Optional.of(Api()), Tokens(), sync, clock, backgroundScope)
        val at = mutableListOf<Long>()
        gateway.onWakeUp { at += testScheduler.currentTime }
        gateway.deliver(PushWakeUp("e1", "call", "k1"))
        assertEquals(0, sync.asked)
        assertEquals(listOf(0L), at)
        // Nor does anything that names no circle: an emergency contact above all.
        for (target in listOf("contact-alert", "contact-request", "automation")) gateway.deliver(PushWakeUp("e-$target", target, "x"))
        assertEquals(0, sync.asked)
        assertEquals(listOf(0L, 0L, 0L, 0L), at)
        gateway.deliver(PushWakeUp("e2", "safety", "c1"))
        assertEquals(1, sync.asked)
        assertEquals(PushGateway.CIRCLE_REFRESH_MILLIS, at.last())
    }

    @Test
    fun `only a well-formed identifiers-only wake-up is acted on`() {
        assertEquals(PushWakeUp("e1", "circle", "c1"), CiravaMessagingService.parse(mapOf("eventId" to "e1", "targetType" to "circle", "targetId" to "c1", "extra" to "ignored")))
        assertNull(CiravaMessagingService.parse(mapOf("eventId" to "e1", "targetType" to "circle")))
        assertNull(CiravaMessagingService.parse(mapOf("eventId" to "", "targetType" to "circle", "targetId" to "c1")))
        assertNull(CiravaMessagingService.parse(mapOf("eventId" to "x".repeat(65), "targetType" to "circle", "targetId" to "c1")))
        assertNull(CiravaMessagingService.parse(emptyMap()))
    }

    @Test
    fun `the account line never carries a token or a project`() {
        val f = java.time.format.DateTimeFormatter.ISO_INSTANT
        val lines = listOf(PushState.Registered(now), PushState.Registering, PushState.AwaitingToken, PushState.SignedOut, PushState.Unavailable("This build has no push settings".raw()))
            .map { com.cirava.app.features.auth.pushStatusText(it, f).en() }
        assertTrue(lines.all { it.startsWith("Live updates: ") })
        assertTrue(lines.none { it.contains("token", ignoreCase = true) || it.contains("firebase", ignoreCase = true) })
        assertTrue(lines[0].contains("on"))
        assertTrue(lines.drop(1).all { it.contains("open the app") || it.contains("sign in") })
    }
}
