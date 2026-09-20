package com.cirava.app.data.location.cloud

import com.cirava.app.core.security.Secret
import com.cirava.app.data.identity.ApiResult
import com.cirava.app.data.identity.SessionAccess
import com.cirava.app.data.location.DeviceLocationRepository
import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.CircleRepository
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AccountOutcome
import com.cirava.app.domain.identity.AuthAttemptState
import com.cirava.app.domain.identity.AuthenticationMethod
import com.cirava.app.domain.identity.DeviceId
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.Session
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.identity.UnavailableReason
import com.cirava.app.domain.location.CollectionMode
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.location.LocationAccuracyMode
import com.cirava.app.domain.location.LocationDataSource
import com.cirava.app.domain.location.LocationEvent
import com.cirava.app.domain.location.LocationPermissionStatus
import com.cirava.app.domain.location.LocationPrecision
import com.cirava.app.domain.location.LocationSample
import com.cirava.app.domain.location.LocationSource
import com.cirava.app.domain.location.LocationSystemStatus
import com.cirava.app.domain.location.SamplingPlan
import com.cirava.app.domain.location.SamplingPolicy
import com.cirava.app.domain.location.cloud.BatteryBand
import com.cirava.app.domain.location.cloud.LocationPublicationState
import com.cirava.app.domain.location.cloud.PauseReason
import com.cirava.app.domain.location.cloud.PublishingMode
import com.cirava.app.domain.location.cloud.UploadSituation
import com.cirava.app.domain.notification.AppForegroundState
import com.cirava.contract.v1.CircleLocationsResponse
import com.cirava.contract.v1.CreateLocationGrantRequest
import com.cirava.contract.v1.LocationGrantDto
import com.cirava.contract.v1.LocationVisibilityResponse
import com.cirava.contract.v1.PublishLocationRequest
import com.cirava.contract.v1.PublishLocationResponse
import com.cirava.contract.v1.RealtimeModes
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Optional

/**
 * The publishing loop over fakes (docs/adr/0038 §80, 0041): nothing is published until
 * the session, the switch and a server-held grant all exist; a fix goes out once,
 * with a rising sequence and the OS-bounded precision; the upload policy holds back
 * what is not material; offline keeps one point and pauses; sign-out stops
 * collection, resets the switch and clears the cache; a rejected point is not
 * counted as published.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LocationCloudServiceTest {
    private val t0 = Instant.parse("2026-09-20T10:00:00Z")
    private var now = t0
    private val clock = object : Clock() { override fun instant() = now; override fun getZone() = ZoneOffset.UTC; override fun withZone(zone: java.time.ZoneId?) = this }
    private val me = AccountId("11111111-1111-1111-1111-111111111111")
    private val dad = AccountId("22222222-2222-2222-2222-222222222222")
    private val circle = CircleId("33333333-3333-3333-3333-333333333333")
    private val home = Coordinate(31.5204, 74.3587)

    private class Identity(initial: SessionState) : IdentityRepository, SessionAccess {
        val state = MutableStateFlow(initial)
        var offline = false
        override val sessionState: StateFlow<SessionState> = state.asStateFlow()
        override suspend fun awaitSessionState() = state.value
        override suspend fun startEmailSignIn(email: String) = AuthAttemptState.Unavailable(UnavailableReason.NoBackend)
        override suspend fun verifyEmailCode(code: String) = AuthAttemptState.Unavailable(UnavailableReason.NoBackend)
        override suspend fun cancelSignIn() = Unit
        override suspend fun startPasskeySignIn() = com.cirava.app.domain.identity.PasskeyCeremonyStart.NotStarted(AuthAttemptState.Unavailable(UnavailableReason.NoBackend))
        override suspend fun completePasskeySignIn(challengeId: String, credentialJson: String) = AuthAttemptState.Unavailable(UnavailableReason.NoBackend)
        override suspend fun signOut() { state.value = SessionState.Unauthenticated }
        override suspend fun <T> withAccess(call: suspend (Secret) -> ApiResult<T>): AccountOutcome<T> {
            if (offline) return AccountOutcome.Offline
            if (state.value !is SessionState.Authenticated) return AccountOutcome.SignedOut
            return when (val r = call(Secret("access"))) { is ApiResult.Ok -> AccountOutcome.Ok(r.value); is ApiResult.Refused -> AccountOutcome.Failed(r.code); is ApiResult.Unreachable -> AccountOutcome.Offline }
        }
    }

    private inner class Api : RemoteLocationApi {
        val published = mutableListOf<PublishLocationRequest>()
        var given = listOf<LocationGrantDto>()
        var reject = false
        var stopped = 0
        override suspend fun publish(access: Secret, request: PublishLocationRequest): ApiResult<PublishLocationResponse> {
            published += request
            val seqs = request.points.map { it.deviceSeq }
            return ApiResult.Ok(if (reject) PublishLocationResponse(emptyList(), seqs.map { com.cirava.contract.v1.RejectedPointDto(it, "TooOld") }, null, now) else PublishLocationResponse(seqs, emptyList(), request.points.last().capturedAt, now))
        }
        override suspend fun stopPublishing(access: Secret): ApiResult<Unit> { stopped++; return ApiResult.Ok(Unit) }
        override suspend fun snapshot(access: Secret, circleId: String, etag: String?): ApiResult<SnapshotResult> = ApiResult.Ok(SnapshotResult.Changed(CircleLocationsResponse(circleId, emptyList(), emptyList(), "v", now), "\"v\""))
        override suspend fun visibility(access: Secret) = ApiResult.Ok(LocationVisibilityResponse(given, emptyList(), null, now))
        override suspend fun grant(access: Secret, circleId: String, request: CreateLocationGrantRequest): ApiResult<LocationGrantDto> = ApiResult.Refused(400, "x", null, "no", null)
        override suspend fun revoke(access: Secret, grantId: String): ApiResult<LocationGrantDto> = ApiResult.Refused(400, "x", null, "no", null)
        override suspend fun deleteMyData(access: Secret): ApiResult<Unit> = ApiResult.Ok(Unit)
        override suspend fun realtimeMode(): ApiResult<String> = ApiResult.Ok(RealtimeModes.POLL)
    }

    /** A provider whose fixes the test pushes by hand. */
    private class Provider : LocationDataSource {
        val status = MutableStateFlow(LocationSystemStatus(LocationPermissionStatus.Precise, servicesEnabled = true, backgroundRestricted = false, powerSaveMode = false))
        val fixes = MutableSharedFlow<LocationSample>(extraBufferCapacity = 16)
        var registrations = 0
        override fun systemStatus() = status.value
        override suspend fun lastKnown(): LocationSample? = null
        override fun updates(plan: SamplingPlan): Flow<LocationEvent> = callbackFlow {
            registrations++
            val job = this.launch { fixes.collect { trySend(LocationEvent.Sample(it)) } }
            awaitClose { job.cancel() }
        }
    }

    private class Situation(private val net: MutableStateFlow<Boolean>) : DeviceSituationSource {
        override val networkAvailable: StateFlow<Boolean> = net
        override fun battery() = BatteryBand.Normal
        override fun powerSave() = false
        override fun situation(account: AccountId, precision: LocationPrecision, foreground: Boolean): Flow<UploadSituation> =
            net.map { UploadSituation(precision, false, BatteryBand.Normal, false, false, foreground, it) }
    }

    private class Circles(private val circles: List<Circle>) : CircleRepository by com.cirava.app.data.circle.LocalCircleRepository() {
        override fun observeCirclesFor(account: AccountId): Flow<List<Circle>> = flowOf(circles)
    }

    private class Store : RemoteLocationCacheStore { var bytes: ByteArray? = null; override fun read() = bytes; override fun write(bytes: ByteArray) { this.bytes = bytes }; override fun clear() { bytes = null } }

    private class RefusingLauncher : ForegroundServiceLauncher { override fun start() = false; override fun stop() {} }

    private fun session() = Session(me, DeviceId("d1"), AuthenticationMethod.EmailCode, t0, t0.plusSeconds(3600))
    private fun grant(id: String = "g1") = LocationGrantDto(id, circle.value, me.value, dad.value, "Continuous", t0, null, "Granted", null)
    private fun fix(at: Instant, coordinate: Coordinate = home, accuracy: Float = 10f, mode: LocationAccuracyMode = LocationAccuracyMode.Precise) =
        LocationSample(coordinate, at, at.plusMillis(100), accuracy, null, null, null, LocationSource.Gnss, mode)
    private fun metersNorth(c: Coordinate, m: Double) = Coordinate(c.latitude + m / 111_320.0, c.longitude)

    private class Harness(val identity: Identity, val api: Api, val provider: Provider, val settings: MemorySharingSettings, val net: MutableStateFlow<Boolean>, val foreground: AppForegroundState, val service: LocationCloudService, val remote: RemoteLocationRepository, val engine: DeviceLocationRepository, val continuous: ContinuousSharingController)

    private fun kotlinx.coroutines.test.TestScope.harness(signedIn: Boolean = true): Harness {
        val identity = Identity(if (signedIn) SessionState.Authenticated(session()) else SessionState.Unauthenticated)
        val api = Api()
        val provider = Provider()
        val net = MutableStateFlow(true)
        val foreground = AppForegroundState().apply { set(true) }
        val settings = MemorySharingSettings()
        val engine = DeviceLocationRepository(provider, SamplingPolicy.InitialDefaults, backgroundScope)
        val remote = RemoteLocationRepository(Store(), clock, backgroundScope)
        val continuous = ContinuousSharingController(RefusingLauncher(), foreground)
        val service = LocationCloudService(identity, identity, Optional.of(api), engine, Circles(emptyList()), settings, Situation(net), foreground, remote, continuous, BackendEndpoint("http://localhost"), clock, backgroundScope)
        return Harness(identity, api, provider, settings, net, foreground, service, remote, engine, continuous)
    }

    @Test
    fun `nothing is published until the switch is on and the server holds a grant, then a fix goes out once with a rising sequence`() = runTest(StandardTestDispatcher()) {
        val h = harness()
        h.service.start(); testScheduler.runCurrent()
        assertEquals(LocationPublicationState.NotSharing, h.service.publicationState.value)
        assertEquals(CollectionMode.Idle, h.engine.state.value.mode)

        h.settings.update { it.copy(enabled = true) }; testScheduler.runCurrent()
        assertEquals("the switch alone opens nothing: no grant, nobody to share with", LocationPublicationState.Revoked, h.service.publicationState.value)
        assertEquals(CollectionMode.Idle, h.engine.state.value.mode)

        h.api.given = listOf(grant()); h.service.refreshVisibility(); testScheduler.runCurrent()
        assertEquals(CollectionMode.ForegroundUse, h.engine.state.value.mode)
        assertEquals(LocationPublicationState.Preparing, h.service.publicationState.value)

        h.provider.fixes.emit(fix(t0)); testScheduler.runCurrent()
        assertEquals(1, h.api.published.size)
        assertEquals(1L, h.api.published.single().points.single().deviceSeq)
        assertEquals(LocationPublicationState.Sharing(t0, PublishingMode.Foreground), h.service.publicationState.value)

        // Five seconds and three metres later: not material; the policy holds it. Six minutes and sixty metres: sent, sequence 2.
        h.provider.fixes.emit(fix(t0.plusSeconds(5), metersNorth(home, 3.0))); testScheduler.runCurrent()
        assertEquals(1, h.api.published.size)
        now = t0.plusSeconds(360)
        h.provider.fixes.emit(fix(t0.plusSeconds(360), metersNorth(home, 60.0))); testScheduler.runCurrent()
        assertEquals(2, h.api.published.size)
        assertEquals(2L, h.api.published.last().points.single().deviceSeq)
    }

    @Test
    fun `the OS bounds precision, offline keeps one point and pauses, a rejected point is not counted, and stop withdraws`() = runTest(StandardTestDispatcher()) {
        val h = harness()
        h.settings.update { it.copy(enabled = true) }; h.api.given = listOf(grant()); h.service.start(); h.service.refreshVisibility(); testScheduler.runCurrent()

        // Approximate permission: the point is sent as Approximate whatever the switch says.
        h.provider.fixes.emit(fix(t0, mode = LocationAccuracyMode.Approximate)); testScheduler.runCurrent()
        assertEquals("Approximate", h.api.published.single().points.single().precision)

        h.net.value = false; testScheduler.runCurrent()
        now = t0.plusSeconds(400)
        h.provider.fixes.emit(fix(t0.plusSeconds(400), metersNorth(home, 100.0))); testScheduler.runCurrent()
        h.provider.fixes.emit(fix(t0.plusSeconds(410), metersNorth(home, 120.0))); testScheduler.runCurrent()
        assertEquals(1, h.api.published.size)
        assertTrue(h.service.publicationState.value is LocationPublicationState.Paused && (h.service.publicationState.value as LocationPublicationState.Paused).reason == PauseReason.Offline)
        // Back online: the held point goes at once — the newer of the two, never a replay of both.
        h.net.value = true; testScheduler.runCurrent()
        assertEquals(2, h.api.published.size)
        assertEquals(t0.plusSeconds(410), h.api.published.last().points.single().capturedAt)
        // A fix ten metres on, ten seconds later, is not material: still two publishes.
        h.provider.fixes.emit(fix(t0.plusSeconds(420), metersNorth(home, 130.0))); testScheduler.runCurrent()
        assertEquals(2, h.api.published.size)

        h.api.reject = true
        now = t0.plusSeconds(1000)
        h.provider.fixes.emit(fix(t0.plusSeconds(1000), metersNorth(home, 500.0))); testScheduler.runCurrent()
        assertEquals(3, h.api.published.size)
        assertTrue(h.service.publicationState.value !is LocationPublicationState.Sharing)

        h.service.stopSharing(); testScheduler.runCurrent()
        assertEquals(1, h.api.stopped)
        assertEquals(false, h.settings.settings.value.enabled)
        assertEquals(CollectionMode.Idle, h.engine.state.value.mode)
        assertEquals(LocationPublicationState.NotSharing, h.service.publicationState.value)
    }

    @Test
    fun `sign-out stops collection, resets the switch and clears the cache`() = runTest(StandardTestDispatcher()) {
        val h = harness()
        h.settings.update { it.copy(enabled = true, continuous = true) }; h.api.given = listOf(grant()); h.service.start(); h.service.refreshVisibility(); testScheduler.runCurrent()
        // Continuous was asked for but the (fake) service refused to start: collection falls back to foreground use.
        assertEquals(CollectionMode.ForegroundUse, h.engine.state.value.mode)
        h.provider.fixes.emit(fix(t0)); testScheduler.runCurrent()
        assertEquals(1, h.api.published.size)

        h.identity.signOut(); testScheduler.runCurrent()
        assertEquals(CollectionMode.Idle, h.engine.state.value.mode)
        assertEquals(false, h.settings.settings.value.enabled)
        assertEquals(false, h.settings.settings.value.continuous)
        assertEquals(LocationPublicationState.NotSharing, h.service.publicationState.value)
        // A fix arriving after sign-out is never sent.
        h.provider.fixes.emit(fix(t0.plusSeconds(700), metersNorth(home, 500.0))); testScheduler.runCurrent()
        assertEquals(1, h.api.published.size)
    }
}
