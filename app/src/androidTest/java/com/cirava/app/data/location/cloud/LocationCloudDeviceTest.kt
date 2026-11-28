package com.cirava.app.data.location.cloud

import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.cirava.app.BuildConfig
import com.cirava.app.MainActivity
import com.cirava.app.core.security.Secret
import com.cirava.app.data.circle.BackendCircleCommands
import com.cirava.app.data.circle.CachedCircleRepository
import com.cirava.app.data.circle.CircleCacheStore
import com.cirava.app.data.circle.CircleSync
import com.cirava.app.data.circle.KtorCircleApi
import com.cirava.app.data.identity.ApiResult
import com.cirava.app.data.identity.BackendIdentityRepository
import com.cirava.app.data.identity.DeviceDescriptorProvider
import com.cirava.app.data.identity.KtorIdentityApi
import com.cirava.app.data.identity.SecureCredentialStore
import com.cirava.app.data.identity.StoredSession
import com.cirava.app.data.location.AndroidLocationDataSource
import com.cirava.app.data.location.DeviceLocationRepository
import com.cirava.app.data.location.FusedLocationDataSource
import com.cirava.app.data.location.LocationProviderSelector
import com.cirava.app.domain.circle.CircleKind
import com.cirava.app.domain.circle.CircleOutcome
import com.cirava.app.domain.circle.InvitationLink
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AccountOutcome
import com.cirava.app.domain.identity.AuthAttemptState
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.location.LocationFreshness
import com.cirava.app.domain.location.LocationPrecision
import com.cirava.app.domain.location.SamplingPolicy
import com.cirava.app.domain.location.TimestampPolicy
import com.cirava.app.domain.location.cloud.BatteryBand
import com.cirava.app.domain.location.cloud.LocationPublicationState
import com.cirava.app.domain.location.cloud.UploadSituation
import com.cirava.app.domain.notification.AppForegroundState
import com.cirava.contract.v1.CreateLocationGrantRequest
import com.cirava.contract.v1.DeviceDescriptor
import com.cirava.contract.v1.LocationPointDto
import com.cirava.contract.v1.PublishLocationRequest
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.util.Optional

/**
 * The proof docs/adr/0038 §181 asks for, on the phone against the LAN backend: three full
 * client stacks (A, B, C) in one process. A's real provider (fused or platform, whichever
 * the selector chooses on this device) feeds A's real `LocationCloudService`, which
 * publishes only after A granted B; B's real WebSocket delivers A's point into B's real
 * cache with truthful freshness; C, a member without a grant, sees nothing; A revokes B
 * and B's marker is gone before A's next point, which reaches nobody. The stream is the
 * OkHttp WebSocket to the real Ktor endpoint; nothing is faked below the provider.
 * Skipped, and said so, without `CIRAVA_BACKEND_BASE_URL`.
 */
class LocationCloudDeviceTest {
    private val baseUrl = BuildConfig.BACKEND_BASE_URL.trim()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val http = KtorIdentityApi.defaultClient()
    private val clock = Clock.systemUTC()
    private val foreground = AppForegroundState().apply { set(true) }

    private class MemoryCredentials : SecureCredentialStore {
        private var value: StoredSession? = null
        override suspend fun read() = value
        override suspend fun write(stored: StoredSession) { value = stored }
        override suspend fun clear() { value = null }
    }

    private class MemoryCircleCache : CircleCacheStore { private var bytes: ByteArray? = null; override fun read() = bytes; override fun write(bytes: ByteArray) { this.bytes = bytes }; override fun clear() { bytes = null } }
    private class MemoryLocationCache : RemoteLocationCacheStore { private var bytes: ByteArray? = null; override fun read() = bytes; override fun write(bytes: ByteArray) { this.bytes = bytes }; override fun clear() { bytes = null } }
    private class Online : DeviceSituationSource {
        override val networkAvailable: StateFlow<Boolean> = MutableStateFlow(true)
        override fun battery() = BatteryBand.Normal
        override fun powerSave() = false
        override fun situation(account: AccountId, precision: LocationPrecision, foreground: Boolean): Flow<UploadSituation> = flowOf(UploadSituation(precision, false, BatteryBand.Normal, false, false, true, true))
    }
    private class NoService : ForegroundServiceLauncher { override fun start() = false; override fun stop() {} }

    private inner class Client(val name: String) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val email = "device-loc-$name-${System.currentTimeMillis()}@example.com"
        val identity = BackendIdentityRepository(
            MemoryCredentials(), clock, scope, Optional.of(KtorIdentityApi(baseUrl)),
            object : DeviceDescriptorProvider { override fun describe(deviceId: String) = DeviceDescriptor(deviceId, "Xiaomi ($name)", "android", "test") }
        )
        val circleApi = KtorCircleApi(baseUrl)
        val circles = CachedCircleRepository(MemoryCircleCache(), scope)
        val commands = BackendCircleCommands(circleApi, identity, circles, clock)
        val sync = CircleSync(identity, circles, Optional.of(circleApi), identity, foreground, clock, scope)
        val locationApi = KtorRemoteLocationApi(baseUrl)
        val remote = RemoteLocationRepository(MemoryLocationCache(), clock, scope)
        val settings = MemorySharingSettings()
        val selector = LocationProviderSelector(context, FusedLocationDataSource(context, clock, TimestampPolicy.InitialDefaults), AndroidLocationDataSource(context, clock, TimestampPolicy.InitialDefaults))
        val engine = DeviceLocationRepository(selector, SamplingPolicy.InitialDefaults, scope)
        val cloud = LocationCloudService(identity, identity, Optional.of(locationApi), engine, circles, settings, Online(), foreground, remote, ContinuousSharingController(NoService(), foreground), BackendEndpoint(baseUrl), clock, scope)

        suspend fun signIn(): AccountId {
            val started = identity.startEmailSignIn(email)
            assertTrue(started.toString(), started is AuthAttemptState.AwaitingCode)
            assertEquals(AuthAttemptState.Idle, identity.verifyEmailCode(lastCode(email)))
            return (identity.sessionState.value as SessionState.Authenticated).session.accountId
        }

        suspend fun <T> api(call: suspend (Secret) -> ApiResult<T>): T = (identity.withAccess(call) as AccountOutcome.Ok).value

        suspend fun sees(circleId: com.cirava.app.domain.circle.CircleId, subject: AccountId, within: Long = 20_000): Boolean =
            withTimeoutOrNull(within) { remote.observe(circleId).first { it?.visible?.containsKey(subject) == true }; true } ?: false

        suspend fun stopsSeeing(circleId: com.cirava.app.domain.circle.CircleId, subject: AccountId, within: Long = 20_000): Boolean =
            withTimeoutOrNull(within) { remote.observe(circleId).first { it != null && !it.visible.containsKey(subject) }; true } ?: false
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
    fun aRealFixOnOnePhoneReachesOnlyTheAuthorizedPhoneAndStopsOnRevocation(): Unit = runBlocking {
        // Without a visible activity Android hands this process no fixes at all (docs/ops/location-provider-benchmark.md).
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            val a = Client("a"); val b = Client("b"); val c = Client("c")
            val aId = a.signIn(); val bId = b.signIn(); val cId = c.signIn()

            // One circle, three active members.
            val circle = (a.commands.create(aId, "Family", CircleKind.Permanent) as CircleOutcome.Ok).value
            for (m in listOf(b to bId, c to cId)) {
                val link = InvitationLink.build((a.commands.createInvitationLink(aId, circle.id) as CircleOutcome.Ok).value.token)
                assertTrue(m.first.commands.join(m.second, InvitationLink.parse(link)!!) is CircleOutcome.Ok)
                assertTrue(a.sync.refresh())
                assertTrue(a.commands.confirm(aId, circle.id, m.second) is CircleOutcome.Ok)
            }
            listOf(a, b, c).forEach { it.sync.refresh() }

            // B and C open their maps: snapshots, then the realtime stream.
            b.cloud.start(); c.cloud.start()
            withTimeout(15_000) { b.cloud.realtime.first { it is RealtimeState.Connected }; c.cloud.realtime.first { it is RealtimeState.Connected } }
            assertEquals("websocket", b.cloud.mode)

            // A turns sharing on. Nobody has a grant yet: A's phone publishes nothing and says why.
            a.cloud.start() // binds the settings to A, signed in (docs/adr/0054)
            a.settings.update { it.copy(decision = SharingDecision.Enabled) }
            withTimeout(15_000) { a.cloud.publicationState.first { it == LocationPublicationState.Revoked } }

            // A shares with B. A's real provider now feeds A's real service, which publishes; B's real stream receives.
            val grant = a.api { a.locationApi.grant(it, circle.id.value, CreateLocationGrantRequest(bId.value)) }
            assertEquals("Granted", grant.state)
            assertTrue(a.cloud.refreshVisibility())
            withTimeout(90_000) { a.cloud.publicationState.first { it is LocationPublicationState.Sharing } }
            assertTrue("B receives A's point over the stream", b.sees(circle.id, aId, within = 30_000))
            val seen = b.remote.observe(circle.id).first()!!.visible[aId]!!
            assertEquals(LocationFreshness.Live, seen.freshness(clock.instant()))
            assertTrue(seen.deviceSeq >= 1)
            assertTrue("C, a member without a grant, sees nothing of A", c.remote.observe(circle.id).first()?.visible?.containsKey(aId) != true)
            assertEquals(com.cirava.app.domain.location.cloud.RemoteLocationUnavailableReason.NotAuthorized, c.remote.observe(circle.id).first()!!.unavailable.single { it.account == aId }.reason)

            // A revokes B: B's marker is gone before A's next point exists.
            a.api { a.locationApi.revoke(it, grant.grantId) }
            assertTrue("B's cached marker disappears on revocation", b.stopsSeeing(circle.id, aId))
            val bCount = b.remote.observe(circle.id).first()!!.visible[aId]?.deviceSeq
            assertNull(bCount)
            // A's next point (sent by hand, as A's device would) reaches nobody.
            val next = a.api { a.locationApi.publish(it, PublishLocationRequest(listOf(LocationPointDto(9_999, seen.coordinate.latitude, seen.coordinate.longitude, clock.instant(), 10f, "Gnss", "Precise", false)))) }
            assertEquals(listOf(9_999L), next.accepted)
            assertTrue(withTimeoutOrNull(3_000) { b.remote.observe(circle.id).first { it?.visible?.containsKey(aId) == true } } == null)
            assertTrue(c.remote.observe(circle.id).first()?.visible?.containsKey(aId) != true)

            // A stops: the switch goes off, the server withdraws the point, and A's engine is released.
            a.cloud.stopSharing()
            withTimeout(10_000) { a.cloud.publicationState.first { it == LocationPublicationState.NotSharing } }
            assertNull(a.api { a.locationApi.visibility(it) }.latest)

            listOf(a, b, c).forEach { it.identity.signOut() }
        } finally {
            scenario.close()
        }
    }
}
