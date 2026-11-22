package com.cirava.app.data.push

import com.cirava.app.BuildConfig
import com.cirava.app.data.circle.BackendCircleCommands
import com.cirava.app.data.circle.CachedCircleRepository
import com.cirava.app.data.circle.CircleCacheStore
import com.cirava.app.data.circle.CircleSync
import com.cirava.app.data.circle.KtorCircleApi
import com.cirava.app.data.identity.BackendIdentityRepository
import com.cirava.app.data.identity.DeviceDescriptorProvider
import com.cirava.app.data.identity.KtorIdentityApi
import com.cirava.app.data.identity.SecureCredentialStore
import com.cirava.app.data.identity.StoredSession
import com.cirava.app.domain.circle.CircleEvent
import com.cirava.app.domain.circle.CircleKind
import com.cirava.app.domain.circle.CircleOutcome
import com.cirava.app.domain.circle.InvitationLink
import com.cirava.app.domain.circle.MembershipState
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AuthAttemptState
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.notification.AppForegroundState
import com.cirava.app.domain.notification.PushState
import com.cirava.app.domain.notification.PushWakeUp
import com.cirava.contract.v1.DeviceDescriptor
import com.cirava.contract.v1.PushKeys
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.time.Clock
import java.util.Optional
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Push end to end minus the platform's radio (docs/adr/0036): two full client stacks on
 * this phone against the developer's backend over the LAN. Ben's phone registers its
 * push address for its session through the real gateway; Ben joins Ana's circle by link
 * and Ana confirms him from her phone; the backend's fan-out records the exact wake-up it
 * would have handed to FCM; that wake-up goes through the real messaging-service parser
 * and gateway, and Ben's cache and event pipeline learn he is a member without the app
 * having been opened. After Ben signs out, his address is never woken again. What this
 * cannot prove is FCM's own delivery; that needs the Firebase project (infra/cloud/README.md)
 * and is verified there. Skipped, and said so, when no backend address is configured.
 */
class PushDeviceTest {
    private val baseUrl = BuildConfig.BACKEND_BASE_URL.trim()
    private val http = KtorIdentityApi.defaultClient()
    private val clock = Clock.systemUTC()

    private class MemoryCredentials : SecureCredentialStore {
        private var value: StoredSession? = null
        override suspend fun read() = value
        override suspend fun write(stored: StoredSession) { value = stored }
        override suspend fun clear() { value = null }
    }

    private class MemoryCache : CircleCacheStore {
        private var bytes: ByteArray? = null
        override fun read() = bytes
        override fun write(bytes: ByteArray) { this.bytes = bytes }
        override fun clear() { bytes = null }
    }

    /** A push platform that issued one fixed address to this "install". */
    private class FixedToken(value: String) : PushTokenSource {
        override val token: StateFlow<String?> = MutableStateFlow(value)
        override val failure: StateFlow<com.cirava.app.core.text.UiText?> = MutableStateFlow(null)
        override fun start() = Unit
    }

    private inner class Client(val name: String) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val email = "device-push-$name-${System.currentTimeMillis()}@example.com"
        val pushToken = "device-test-token-$name-${System.nanoTime()}"
        val identity = BackendIdentityRepository(
            MemoryCredentials(), clock, scope, Optional.of(KtorIdentityApi(baseUrl)),
            object : DeviceDescriptorProvider { override fun describe(deviceId: String) = DeviceDescriptor(deviceId, "Xiaomi ($name)", "android", "test") }
        )
        val circleApi = KtorCircleApi(baseUrl)
        val cache = CachedCircleRepository(MemoryCache(), scope)
        val commands = BackendCircleCommands(circleApi, identity, cache, clock)
        val sync = CircleSync(identity, cache, Optional.of(circleApi), identity, AppForegroundState(), clock, scope)
        val gateway = PushGateway(identity, identity, Optional.of(KtorPushApi(baseUrl)), FixedToken(pushToken), sync, clock, scope)
        val events = CopyOnWriteArrayList<CircleEvent>()
        val wakeUps = CopyOnWriteArrayList<PushWakeUp>()
        init {
            scope.launch { cache.events.collect { events += it } }
            scope.launch { gateway.wakeUps.collect { wakeUps += it } }
        }

        suspend fun signIn(): AccountId {
            val started = identity.startEmailSignIn(email)
            assertTrue(started.toString(), started is AuthAttemptState.AwaitingCode)
            assertEquals(AuthAttemptState.Idle, identity.verifyEmailCode(lastCode(email)))
            return (identity.sessionState.value as SessionState.Authenticated).session.accountId
        }
    }

    private suspend fun lastCode(email: String): String {
        val body = http.get("$baseUrl/v1/_local/mail?to=$email").bodyAsText()
        val text = Json.parseToJsonElement(body).jsonArray.last().jsonObject["text"]!!.jsonPrimitive.content
        return Regex("code is (\\d{6})").find(text)!!.groupValues[1]
    }

    /** What the developer's backend recorded for a token instead of handing it to FCM. */
    private suspend fun recordedFor(token: String): List<Map<String, String>> {
        val body = http.get("$baseUrl/v1/_local/push?token=$token").bodyAsText()
        return Json.parseToJsonElement(body).jsonArray.map { e -> e.jsonObject.mapValues { it.value.jsonPrimitive.content } }
    }

    private suspend fun awaitRecorded(token: String, circleId: String, atLeast: Int): List<Map<String, String>> = withTimeout(15_000) {
        while (true) {
            val hits = recordedFor(token).filter { it[PushKeys.TARGET_TYPE] == PushKeys.TARGET_CIRCLE && it[PushKeys.TARGET_ID] == circleId }
            if (hits.size >= atLeast) return@withTimeout hits
            yield()
        }
        @Suppress("UNREACHABLE_CODE") emptyList()
    }

    @Before
    fun requireBackend() {
        assumeTrue("CIRAVA_BACKEND_BASE_URL is not configured on this build", baseUrl.isNotEmpty())
        // Before anything signs in: a backend on a real provider would actually send the code.
        com.cirava.app.testing.RequireMailSink.orFail(http, baseUrl)
    }

    @Test
    fun aConfirmationOnOnePhoneWakesTheOtherThroughTheServer(): Unit = runBlocking {
        val ana = Client("ana"); val ben = Client("ben")
        val anaId = ana.signIn(); val benId = ben.signIn()

        // Ben's phone registers its address for this session through the real gateway.
        ben.gateway.start()
        val registered = withTimeout(15_000) { ben.gateway.state.first { it is PushState.Registered } }
        assertTrue(registered.toString(), registered is PushState.Registered)

        // Ana creates a circle; Ben joins by link and is pending. Ana's phone has not heard of him yet.
        val circle = (ana.commands.create(anaId, "Family", CircleKind.Permanent) as CircleOutcome.Ok).value
        val link = InvitationLink.build((ana.commands.createInvitationLink(anaId, circle.id) as CircleOutcome.Ok).value.token)
        val joined = ben.commands.join(benId, InvitationLink.parse(link)!!)
        assertTrue(joined.toString(), joined is CircleOutcome.Ok)
        assertEquals(MembershipState.Pending, ben.cache.getMembership(circle.id, benId)!!.state)
        val beforeConfirm = awaitRecorded(ben.pushToken, circle.id.value, atLeast = 1).size // his own join woke his phones too

        // Ana confirms him from her phone. Ben's phone is not open; nothing on it has changed.
        assertTrue(ana.sync.refresh())
        val confirmed = ana.commands.confirm(anaId, circle.id, benId)
        assertTrue(confirmed.toString(), confirmed is CircleOutcome.Ok)
        assertEquals(MembershipState.Pending, ben.cache.getMembership(circle.id, benId)!!.state)

        // The backend's fan-out produced exactly the wake-up FCM would carry: identifiers, nothing else.
        val recorded = awaitRecorded(ben.pushToken, circle.id.value, atLeast = beforeConfirm + 1)
        val data = recorded.last().filterKeys { it != "at" }
        assertEquals(setOf(PushKeys.EVENT_ID, PushKeys.TARGET_TYPE, PushKeys.TARGET_ID), data.keys)
        val wakeUp = CiravaMessagingService.parse(data)
        assertNotNull(wakeUp)

        // Delivered through the real gateway as the messaging service would: one fetch, then announced.
        assertTrue(ben.gateway.deliver(wakeUp!!))
        assertEquals(MembershipState.Active, ben.cache.getMembership(circle.id, benId)!!.state)
        assertEquals(setOf(anaId, benId), ben.cache.getMemberships(circle.id).map { it.accountId }.toSet())
        withTimeout(5_000) { while (ben.events.none { it is CircleEvent.MemberConfirmed }) yield() }
        withTimeout(5_000) { while (ben.wakeUps.none { it == wakeUp }) yield() }

        // Ben signs out: his address dies with the session, and the next change wakes Ana's phones only.
        val before = recordedFor(ben.pushToken).size
        ben.identity.signOut()
        assertTrue(ana.commands.rename(anaId, circle.id, "Home") is CircleOutcome.Ok)
        withTimeout(15_000) { while (ana.cache.getCircle(circle.id)?.displayName != "Home") { ana.sync.refresh(); yield() } }
        assertEquals("a signed-out phone is never woken", before, recordedFor(ben.pushToken).size)

        assertTrue(ana.commands.dissolve(anaId, circle.id) is CircleOutcome.Ok)
        ana.identity.signOut()
    }
}
