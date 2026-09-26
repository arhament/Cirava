package com.cirava.app.data.circle

import com.cirava.app.BuildConfig
import com.cirava.app.data.circle.BackendCircleCommands.Companion.toServerView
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
import com.cirava.app.domain.circle.Role
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AccountOutcome
import com.cirava.app.domain.identity.AuthAttemptState
import com.cirava.app.domain.identity.SessionState
import com.cirava.contract.v1.DeviceDescriptor
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import java.util.Optional

/**
 * Two people, two full client stacks on this phone, one circle shared through the
 * developer's backend over the LAN (docs/adr/0034): Ana creates and invites, Ben
 * joins with the link, Ana sees him waiting and confirms, Ben's cache learns it and
 * the Phase 7 event pipeline hears it. Deterministic: every step waits for the
 * server's answer. Skipped, and said so, when no backend address is configured.
 */
class CircleBackendDeviceTest {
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

    /** One person's app: identity, circle cache and commands, wired as production wires them. */
    private inner class Client(val name: String) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val email = "device-circle-$name-${System.currentTimeMillis()}@example.com"
        val identity = BackendIdentityRepository(
            MemoryCredentials(), clock, scope, Optional.of(KtorIdentityApi(baseUrl)),
            object : DeviceDescriptorProvider { override fun describe(deviceId: String) = DeviceDescriptor(deviceId, "Xiaomi ($name)", "android", "test") }
        )
        val api = KtorCircleApi(baseUrl)
        val cache = CachedCircleRepository(MemoryCache(), scope)
        val commands = BackendCircleCommands(api, identity, cache, clock)
        val events = java.util.concurrent.CopyOnWriteArrayList<CircleEvent>()
        init { scope.launch { cache.events.collect { events += it } } }

        suspend fun signIn(): AccountId {
            val started = identity.startEmailSignIn(email)
            assertTrue(started.toString(), started is AuthAttemptState.AwaitingCode)
            assertEquals(AuthAttemptState.Idle, identity.verifyEmailCode(lastCode(email)))
            return (identity.sessionState.value as SessionState.Authenticated).session.accountId
        }

        /** What `CircleSync.refresh` does: the snapshot into the cache. */
        suspend fun sync() {
            val r = identity.withAccess { api.snapshot(it) }
            assertTrue(r.toString(), r is AccountOutcome.Ok)
            cache.applyViews((identity.sessionState.value as SessionState.Authenticated).session.accountId, (r as AccountOutcome.Ok).value.circles.map { it.toServerView() }, clock.instant())
        }
    }

    private suspend fun lastCode(email: String): String {
        val body = http.get("$baseUrl/v1/_local/mail?to=$email").bodyAsText()
        val text = Json.parseToJsonElement(body).jsonArray.last().jsonObject["text"]!!.jsonPrimitive.content
        return Regex("code is (\\d{6})").find(text)!!.groupValues[1]
    }

    @Before
    fun requireBackend() {
        assumeTrue("CIRAVA_BACKEND_BASE_URL is not configured on this build", baseUrl.isNotEmpty())
        // Before anything signs in: a backend on a real provider would actually send the code.
        com.cirava.app.testing.RequireMailSink.orFail(http, baseUrl)
    }

    @Test
    fun twoPeopleShareACircleThroughTheServer(): Unit = runBlocking {
        val ana = Client("ana"); val ben = Client("ben")
        val anaId = ana.signIn(); val benId = ben.signIn()

        val created = ana.commands.create(anaId, "Family", CircleKind.Permanent)
        assertTrue(created.toString(), created is CircleOutcome.Ok)
        val circle = (created as CircleOutcome.Ok).value
        assertEquals(Role.Owner, ana.cache.getMembership(circle.id, anaId)!!.role)

        val invitation = ana.commands.createInvitationLink(anaId, circle.id) as CircleOutcome.Ok
        val link = InvitationLink.build(invitation.value.token)

        // Ben follows the link. He is pending, sees the circle and only his own standing.
        val joined = ben.commands.join(benId, InvitationLink.parse(link)!!)
        assertTrue(joined.toString(), joined is CircleOutcome.Ok)
        assertEquals(MembershipState.Pending, (joined as CircleOutcome.Ok).value.state)
        assertEquals(listOf(circle.id), ben.cache.observeCirclesFor(benId).first().map { it.id })
        assertEquals(listOf(benId), ben.cache.getMemberships(circle.id).map { it.accountId })

        // Ana's phone learns of him on its next sync and confirms.
        ana.sync()
        assertEquals(MembershipState.Pending, ana.cache.getMembership(circle.id, benId)!!.state)
        // The event pipeline hears it (the collector runs on another dispatcher; give it a moment, never a sleep).
        withTimeout(5_000) { while (ana.events.none { it is CircleEvent.InvitationAccepted }) kotlinx.coroutines.yield() }
        assertTrue(ana.cache.eventsFor(circle.id).any { it is CircleEvent.InvitationAccepted })
        val confirmed = ana.commands.confirm(anaId, circle.id, benId)
        assertTrue(confirmed.toString(), confirmed is CircleOutcome.Ok)

        // Ben's phone learns it on sync: full membership, everyone visible, and the event pipeline hears it.
        ben.sync()
        assertEquals(MembershipState.Active, ben.cache.getMembership(circle.id, benId)!!.state)
        assertEquals(setOf(anaId, benId), ben.cache.getMemberships(circle.id).map { it.accountId }.toSet())
        withTimeout(5_000) { while (ben.events.none { it is CircleEvent.MemberConfirmed }) kotlinx.coroutines.yield() }
        assertTrue(ben.cache.eventsFor(circle.id).any { it is CircleEvent.CircleCreated })
        assertEquals(CircleSyncState.Synced::class, ben.cache.syncState.value::class)

        // The link is spent; a second use is refused by the server, not guessed by the phone.
        val again = ben.commands.join(benId, InvitationLink.parse(link)!!)
        assertTrue(again.toString(), again is CircleOutcome.Err)

        // Ben leaves; Ana's next sync shows it and her cache keeps the circle.
        assertTrue(ben.commands.leave(benId, circle.id) is CircleOutcome.Ok)
        assertTrue(ben.cache.observeCirclesFor(benId).first().isEmpty())
        ana.sync()
        assertEquals(MembershipState.Left, ana.cache.getMembership(circle.id, benId)!!.state)
        assertTrue(ana.commands.dissolve(anaId, circle.id) is CircleOutcome.Ok)
        assertTrue(ana.cache.observeCirclesFor(anaId).first().isEmpty())

        ana.identity.signOut(); ben.identity.signOut()
    }
}
