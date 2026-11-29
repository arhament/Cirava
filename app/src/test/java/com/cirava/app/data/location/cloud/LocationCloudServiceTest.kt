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
        /** The server's per-device cursor and latest point, as LocationService keeps them. */
        var cursor = -1L
        var latest: java.time.Instant? = null
        val stored = mutableListOf<Long>()
        override suspend fun publish(access: Secret, request: PublishLocationRequest): ApiResult<PublishLocationResponse> {
            published += request
            val seqs = request.points.map { it.deviceSeq }
            if (reject) return ApiResult.Ok(PublishLocationResponse(emptyList(), seqs.map { com.cirava.contract.v1.RejectedPointDto(it, "TooOld") }, latest, now))
            // As the real server: at or below the cursor is "a retry of something already taken": accepted, not stored.
            for (p in request.points) if (p.deviceSeq > cursor) { cursor = p.deviceSeq; stored += p.deviceSeq; if (latest == null || p.capturedAt.isAfter(latest)) latest = p.capturedAt }
            return ApiResult.Ok(PublishLocationResponse(seqs, emptyList(), latest, now))
        }
        override suspend fun stopPublishing(access: Secret): ApiResult<Unit> { stopped++; return ApiResult.Ok(Unit) }
        override suspend fun snapshot(access: Secret, circleId: String, etag: String?): ApiResult<SnapshotResult> = ApiResult.Ok(SnapshotResult.Changed(CircleLocationsResponse(circleId, emptyList(), emptyList(), "v", now), "\"v\""))
        var visibilityReads = 0
        override suspend fun visibility(access: Secret): ApiResult<LocationVisibilityResponse> { visibilityReads++; return ApiResult.Ok(LocationVisibilityResponse(given, emptyList(), null, now)) }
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
        var active = 0
        override fun systemStatus() = status.value
        override suspend fun lastKnown(): LocationSample? = null
        override fun updates(plan: SamplingPlan): Flow<LocationEvent> = callbackFlow {
            registrations++; active++
            val job = this.launch { fixes.collect { trySend(LocationEvent.Sample(it)) } }
            awaitClose { job.cancel(); active-- }
        }
    }

    private class Situation(private val net: MutableStateFlow<Boolean>) : DeviceSituationSource {
        override val networkAvailable: StateFlow<Boolean> = net
        var level: Int? = null
        var plugged: Boolean? = null
        override fun batteryPercent() = level
        override fun charging() = plugged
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

    /** Counts starts and stops, so a test can see there is never a second service. */
    private class CountingLauncher : ForegroundServiceLauncher { var starts = 0; var stops = 0; override fun start(): Boolean { starts++; return true }; override fun stop() { stops++ } }

    /** Android's answer to a service start: refused until location is allowed. */
    private class PermissionLauncher : ForegroundServiceLauncher { var permitted = false; var starts = 0; override fun start(): Boolean { if (!permitted) return false; starts++; return true }; override fun stop() {} }

    private class Notice : SharingResumeNotice { var shown = 0; var visible = false; override fun show() { shown++; visible = true }; override fun cancel() { visible = false } }

    private fun session() = Session(me, DeviceId("d1"), AuthenticationMethod.EmailCode, t0, t0.plusSeconds(3600))
    private fun grant(id: String = "g1") = LocationGrantDto(id, circle.value, me.value, dad.value, "Continuous", t0, null, "Granted", null)
    private fun fix(at: Instant, coordinate: Coordinate = home, accuracy: Float = 10f, mode: LocationAccuracyMode = LocationAccuracyMode.Precise) =
        LocationSample(coordinate, at, at.plusMillis(100), accuracy, null, null, null, LocationSource.Gnss, mode)
    private fun metersNorth(c: Coordinate, m: Double) = Coordinate(c.latitude + m / 111_320.0, c.longitude)

    private class Harness(val identity: Identity, val api: Api, val provider: Provider, val settings: MemorySharingSettings, val net: MutableStateFlow<Boolean>, val situation: Situation, val foreground: AppForegroundState, val service: LocationCloudService, val remote: RemoteLocationRepository, val engine: DeviceLocationRepository, val continuous: ContinuousSharingController, val notice: Notice)

    /**
     * [store] is the phone's settings file: pass the same one to a second harness to stand for the same phone after the
     * process died or the phone restarted. [launcher] stands for Android's answer to a service start; [backgroundAllowed]
     * for "Allow all the time".
     */
    private fun kotlinx.coroutines.test.TestScope.harness(
        signedIn: Boolean = true,
        store: MemorySharingKeyStore = MemorySharingKeyStore(),
        launcher: ForegroundServiceLauncher = RefusingLauncher(),
        inFront: Boolean = true,
        backgroundAllowed: Boolean = false,
        sequences: PublishSequenceStore = MemoryPublishSequenceStore(),
        api: Api = Api()
    ): Harness {
        val identity = Identity(if (signedIn) SessionState.Authenticated(session()) else SessionState.Unauthenticated)
        val provider = Provider()
        val net = MutableStateFlow(true)
        val foreground = AppForegroundState().apply { set(inFront) }
        val settings = MemorySharingSettings(store, if (signedIn) me else null)
        val engine = DeviceLocationRepository(provider, SamplingPolicy.InitialDefaults, backgroundScope)
        val remote = RemoteLocationRepository(Store(), clock, backgroundScope)
        val continuous = ContinuousSharingController(launcher, foreground) { backgroundAllowed }
        val notice = Notice()
        val situation = Situation(net)
        val service = LocationCloudService(identity, identity, Optional.of(api), engine, Circles(emptyList()), settings, situation, foreground, remote, continuous, BackendEndpoint("http://localhost"), clock, backgroundScope, resumeNotice = notice, sequences = sequences)
        return Harness(identity, api, provider, settings, net, situation, foreground, service, remote, engine, continuous, notice)
    }

    private fun on(continuous: Boolean = false): (LocationSharingSettings.Settings) -> LocationSharingSettings.Settings = { it.copy(decision = SharingDecision.Enabled, continuous = continuous) }

    @Test
    fun `nothing is published until the switch is on and the server holds a grant, then a fix goes out once with a rising sequence`() = runTest(StandardTestDispatcher()) {
        val h = harness()
        h.service.start(); testScheduler.runCurrent()
        assertEquals("a new account has not chosen: nothing is sent", LocationPublicationState.NotChosen, h.service.publicationState.value)
        assertEquals(CollectionMode.Idle, h.engine.state.value.mode)

        h.settings.update(on()); testScheduler.runCurrent()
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
        h.settings.update(on()); h.api.given = listOf(grant()); h.service.start(); h.service.refreshVisibility(); testScheduler.runCurrent()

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
        assertEquals(SharingDecision.Paused, h.settings.settings.value.decision)
        assertEquals(CollectionMode.Idle, h.engine.state.value.mode)
        assertEquals(LocationPublicationState.PausedByYou, h.service.publicationState.value)
    }

    @Test
    fun `sign-out stops collection and clears the cache, and keeps the person's decision for their next sign-in`() = runTest(StandardTestDispatcher()) {
        val h = harness()
        h.settings.update(on(continuous = true)); h.api.given = listOf(grant()); h.service.start(); h.service.refreshVisibility(); testScheduler.runCurrent()
        // Continuous was asked for but the (fake) service refused to start: collection falls back to foreground use.
        assertEquals(CollectionMode.ForegroundUse, h.engine.state.value.mode)
        h.provider.fixes.emit(fix(t0)); testScheduler.runCurrent()
        assertEquals(1, h.api.published.size)

        h.identity.signOut(); testScheduler.runCurrent()
        assertEquals(CollectionMode.Idle, h.engine.state.value.mode)
        assertEquals("signed out shows the private defaults", LocationSharingSettings.Settings.Private, h.settings.settings.value)
        assertEquals(LocationPublicationState.NotSharing, h.service.publicationState.value)
        // A fix arriving after sign-out is never sent.
        h.provider.fixes.emit(fix(t0.plusSeconds(700), metersNorth(home, 500.0))); testScheduler.runCurrent()
        assertEquals(1, h.api.published.size)

        // The same person signs in again: their choice is back, they are not asked to turn it on again (docs/adr/0054).
        h.identity.state.value = SessionState.Authenticated(session()); testScheduler.runCurrent()
        assertEquals(SharingDecision.Enabled, h.settings.settings.value.decision)
        assertEquals(true, h.settings.settings.value.continuous)
        // Somebody else signs in on this phone: undecided, nothing of the first person's choice.
        h.identity.signOut(); testScheduler.runCurrent()
        h.identity.state.value = SessionState.Authenticated(Session(dad, DeviceId("d1"), AuthenticationMethod.EmailCode, t0, t0.plusSeconds(3600))); testScheduler.runCurrent()
        assertEquals(SharingDecision.NotConfigured, h.settings.settings.value.decision)
        assertEquals(LocationPublicationState.NotChosen, h.service.publicationState.value)
    }

    // ---- persistent sharing and recovery (docs/adr/0054) ------------------------------------------------------------

    @Test
    fun `a new account sends nothing before it opts in, even with a grant and a fix`() = runTest(StandardTestDispatcher()) {
        val launcher = CountingLauncher()
        val h = harness(launcher = launcher, backgroundAllowed = true)
        h.api.given = listOf(grant()); h.service.start(); h.service.refreshVisibility(); testScheduler.runCurrent()
        h.provider.fixes.emit(fix(t0)); testScheduler.runCurrent()
        assertEquals(LocationPublicationState.NotChosen, h.service.publicationState.value)
        assertEquals(0, h.api.published.size)
        assertEquals(0, launcher.starts)
        assertEquals(CollectionMode.Idle, h.engine.state.value.mode)
    }

    @Test
    fun `opting in starts one service, it keeps running when the app is closed and is never started twice`() = runTest(StandardTestDispatcher()) {
        val launcher = CountingLauncher()
        val h = harness(launcher = launcher)
        h.api.given = listOf(grant()); h.service.start(); h.service.refreshVisibility(); testScheduler.runCurrent()
        h.settings.update(on(continuous = true)); testScheduler.runCurrent()
        assertEquals(1, launcher.starts)
        assertEquals(CollectionMode.ContinuousSharing, h.engine.state.value.mode)
        h.provider.fixes.emit(fix(t0)); testScheduler.runCurrent()
        assertEquals(LocationPublicationState.Sharing(t0, PublishingMode.Continuous), h.service.publicationState.value)

        // The app leaves the screen and comes back, grants are re-read, the precision changes: still one service.
        h.foreground.set(false); testScheduler.runCurrent()
        h.service.refreshVisibility(); testScheduler.runCurrent()
        h.foreground.set(true); testScheduler.runCurrent()
        h.settings.update { it.copy(precision = LocationPrecision.Approximate) }; testScheduler.runCurrent()
        assertEquals(1, launcher.starts)
        assertEquals(0, launcher.stops)
        assertEquals(CollectionMode.ContinuousSharing, h.engine.state.value.mode)
        assertEquals("one location listener, however often the loop re-decided", 1, h.provider.active)
    }

    @Test
    fun `a pause is kept across a restart and nothing restarts it, only the person resumes`() = runTest(StandardTestDispatcher()) {
        val phone = MemorySharingKeyStore()
        val first = CountingLauncher()
        val h = harness(store = phone, launcher = first, backgroundAllowed = true)
        h.settings.update(on(continuous = true)); h.api.given = listOf(grant()); h.service.start(); h.service.refreshVisibility(); testScheduler.runCurrent()
        assertEquals(1, first.starts)
        h.service.stopSharing(); testScheduler.runCurrent()
        assertEquals("the service is stopped", 1, first.stops)
        assertEquals(LocationPublicationState.PausedByYou, h.service.publicationState.value)

        // The process dies and the phone restarts: a new service over the same settings file, in the background, with "Allow all the time".
        val second = CountingLauncher()
        val after = harness(store = phone, launcher = second, inFront = false, backgroundAllowed = true)
        after.api.given = listOf(grant()); after.service.start(); after.service.recoverAfterRestart(); testScheduler.runCurrent()
        assertEquals(SharingDecision.Paused, after.settings.settings.value.decision)
        assertEquals(0, second.starts)
        assertEquals(0, after.notice.shown)
        assertEquals(LocationPublicationState.PausedByYou, after.service.publicationState.value)
        after.provider.fixes.emit(fix(t0)); testScheduler.runCurrent()
        assertEquals(0, after.api.published.size)

        // The person resumes: it starts again.
        after.foreground.set(true); after.settings.update(on(continuous = true)); testScheduler.runCurrent()
        assertEquals(1, second.starts)
        assertEquals(CollectionMode.ContinuousSharing, after.engine.state.value.mode)
    }

    @Test
    fun `after a restart an opted-in person's sharing comes back by itself when Android allows it`() = runTest(StandardTestDispatcher()) {
        val phone = MemorySharingKeyStore()
        harness(store = phone).settings.update(on(continuous = true))
        val launcher = CountingLauncher()
        val h = harness(store = phone, launcher = launcher, inFront = false, backgroundAllowed = true)
        h.api.given = listOf(grant())
        h.service.start(); h.service.recoverAfterRestart(); testScheduler.runCurrent()
        assertEquals(1, launcher.starts)
        assertTrue("grants were read with the app closed", h.api.visibilityReads >= 1)
        assertEquals(CollectionMode.ContinuousSharing, h.engine.state.value.mode)
        h.provider.fixes.emit(fix(t0)); testScheduler.runCurrent()
        assertEquals(1, h.api.published.size)
        assertEquals(0, h.notice.shown)
    }

    @Test
    fun `without Allow all the time a restart offers a tap to resume, sends nothing, and the tap or opening the app resumes`() = runTest(StandardTestDispatcher()) {
        val phone = MemorySharingKeyStore()
        harness(store = phone).settings.update(on(continuous = true))
        val launcher = CountingLauncher()
        val h = harness(store = phone, launcher = launcher, inFront = false, backgroundAllowed = false)
        h.api.given = listOf(grant())
        h.service.start(); h.service.recoverAfterRestart(); testScheduler.runCurrent()
        assertEquals("no background start was attempted", 0, launcher.starts)
        assertTrue(h.notice.visible)
        val state = h.service.publicationState.value
        assertTrue("$state", state is LocationPublicationState.Paused && state.reason == PauseReason.BackgroundPermissionRequired)
        h.provider.fixes.emit(fix(t0)); testScheduler.runCurrent()
        assertEquals(0, h.api.published.size)

        // The person opens Cirava: the service starts from the visible app, the offer goes away.
        h.foreground.set(true); testScheduler.runCurrent()
        assertEquals(1, launcher.starts)
        assertEquals(false, h.notice.visible)
        assertEquals(CollectionMode.ContinuousSharing, h.engine.state.value.mode)
    }

    @Test
    fun `the resume tap starting the service is picked up without a second start`() = runTest(StandardTestDispatcher()) {
        val phone = MemorySharingKeyStore()
        harness(store = phone).settings.update(on(continuous = true))
        val launcher = CountingLauncher()
        val h = harness(store = phone, launcher = launcher, inFront = false, backgroundAllowed = false)
        h.api.given = listOf(grant()); h.service.start(); h.service.refreshVisibility(); testScheduler.runCurrent()
        assertTrue(h.notice.visible)
        // ContinuousSharingService reached the foreground from the notification's tap.
        h.continuous.serviceStarted(); testScheduler.runCurrent()
        assertEquals(0, launcher.starts)
        assertEquals(CollectionMode.ContinuousSharing, h.engine.state.value.mode)
        assertEquals(false, h.notice.visible)
    }

    @Test
    fun `a revoked permission stops sending and says so, without changing the decision, it resumes when granted again`() = runTest(StandardTestDispatcher()) {
        val h = harness()
        h.settings.update(on()); h.api.given = listOf(grant()); h.service.start(); h.service.refreshVisibility(); testScheduler.runCurrent()
        h.provider.fixes.emit(fix(t0)); testScheduler.runCurrent()
        assertEquals(1, h.api.published.size)

        h.provider.status.value = h.provider.status.value.copy(permission = LocationPermissionStatus.NotGranted)
        h.engine.refreshSystemStatus(); testScheduler.runCurrent()
        val state = h.service.publicationState.value
        assertTrue("$state", state is LocationPublicationState.Paused && state.reason == PauseReason.PermissionRestricted)
        assertEquals(SharingDecision.Enabled, h.settings.settings.value.decision)

        h.provider.status.value = h.provider.status.value.copy(permission = LocationPermissionStatus.Precise)
        h.engine.refreshSystemStatus(); testScheduler.runCurrent()
        now = t0.plusSeconds(700)
        h.provider.fixes.emit(fix(t0.plusSeconds(700), metersNorth(home, 500.0))); testScheduler.runCurrent()
        assertEquals(2, h.api.published.size)
    }

    @Test
    fun `when the last grant ends the service stops, nobody else is sent anything`() = runTest(StandardTestDispatcher()) {
        val launcher = CountingLauncher()
        val h = harness(launcher = launcher)
        h.settings.update(on(continuous = true)); h.api.given = listOf(grant()); h.service.start(); h.service.refreshVisibility(); testScheduler.runCurrent()
        assertEquals(1, launcher.starts)
        h.api.given = emptyList(); h.service.refreshVisibility(); testScheduler.runCurrent()
        assertEquals(LocationPublicationState.Revoked, h.service.publicationState.value)
        assertEquals(1, launcher.stops)
        h.provider.fixes.emit(fix(t0)); testScheduler.runCurrent()
        assertEquals(0, h.api.published.size)
        assertEquals(SharingDecision.Enabled, h.settings.settings.value.decision)
    }

    @Test
    fun `with the app closed, grants are re-read now and then, only for a person who shares`() = runTest(StandardTestDispatcher()) {
        val shares = harness(inFront = false)
        shares.settings.update(on(continuous = true)); shares.api.given = listOf(grant()); shares.service.start(); testScheduler.runCurrent()
        val once = shares.api.visibilityReads
        assertTrue(once >= 1)
        testScheduler.advanceTimeBy(15 * 60_000L + 1); testScheduler.runCurrent()
        assertTrue(shares.api.visibilityReads > once)

        val undecided = harness(inFront = false)
        undecided.service.start(); testScheduler.advanceTimeBy(30 * 60_000L); testScheduler.runCurrent()
        assertEquals(0, undecided.api.visibilityReads)
    }

    @Test
    fun `recovery does nothing for someone who never opted in or who is signed out`() = runTest(StandardTestDispatcher()) {
        val launcher = CountingLauncher()
        val undecided = harness(launcher = launcher, inFront = false, backgroundAllowed = true)
        undecided.api.given = listOf(grant()); undecided.service.start(); undecided.service.recoverAfterRestart(); testScheduler.runCurrent()
        assertEquals(0, launcher.starts); assertEquals(0, undecided.notice.shown)

        val out = harness(signedIn = false, launcher = launcher, inFront = false, backgroundAllowed = true)
        out.service.start(); out.service.recoverAfterRestart(); testScheduler.runCurrent()
        assertEquals(0, launcher.starts); assertEquals(0, out.api.visibilityReads)
    }

    @Test
    fun `after a restart the next point is stored, not mistaken for a retry, and sharing is claimed only when the server holds it`() = runTest(StandardTestDispatcher()) {
        val server = Api()
        val phone = MemorySharingKeyStore()
        val install = MemoryPublishSequenceStore() // the phone's sequence file: the same across the restart
        val before = harness(store = phone, api = server, sequences = install)
        before.settings.update(on()); server.given = listOf(grant()); before.service.start(); before.service.refreshVisibility(); testScheduler.runCurrent()
        before.provider.fixes.emit(fix(t0)); testScheduler.runCurrent()
        now = t0.plusSeconds(400)
        before.provider.fixes.emit(fix(t0.plusSeconds(400), metersNorth(home, 100.0))); testScheduler.runCurrent()
        assertEquals(listOf(1L, 2L), server.stored)

        // The process restarts: a new service, the same phone, the same server.
        val after = harness(store = phone, api = server, sequences = install)
        after.service.start(); after.service.refreshVisibility(); testScheduler.runCurrent()
        now = t0.plusSeconds(800)
        after.provider.fixes.emit(fix(t0.plusSeconds(800), metersNorth(home, 300.0))); testScheduler.runCurrent()
        assertEquals("the first point after the restart is stored", listOf(1L, 2L, 3L), server.stored)
        assertEquals(LocationPublicationState.Sharing(t0.plusSeconds(800), PublishingMode.Foreground), after.service.publicationState.value)
    }

    @Test
    fun `a point the server answers as accepted but did not store is not reported as sharing`() = runTest(StandardTestDispatcher()) {
        val server = Api().apply { cursor = 50L; latest = t0.minusSeconds(3600) } // a cursor left by an older version
        val h = harness(api = server) // a fresh counter, as before the fix
        h.settings.update(on()); server.given = listOf(grant()); h.service.start(); h.service.refreshVisibility(); testScheduler.runCurrent()
        h.provider.fixes.emit(fix(t0)); testScheduler.runCurrent()
        assertTrue("nothing was stored", server.stored.isEmpty())
        assertTrue("${h.service.publicationState.value}", h.service.publicationState.value !is LocationPublicationState.Sharing)
    }

    @Test
    fun `continuous sharing starts its service as soon as location is allowed again, without leaving the app`() = runTest(StandardTestDispatcher()) {
        val launcher = PermissionLauncher()
        val h = harness(launcher = launcher)
        h.provider.status.value = h.provider.status.value.copy(permission = LocationPermissionStatus.NotGranted)
        h.engine.refreshSystemStatus()
        h.settings.update(on(continuous = true)); h.api.given = listOf(grant()); h.service.start(); h.service.refreshVisibility(); testScheduler.runCurrent()
        assertEquals(0, launcher.starts)
        val denied = h.service.publicationState.value
        assertTrue("$denied", denied is LocationPublicationState.Paused && denied.reason == PauseReason.PermissionRestricted)

        // The person allows location in Android's dialog, Cirava still in front.
        launcher.permitted = true
        h.provider.status.value = h.provider.status.value.copy(permission = LocationPermissionStatus.Precise)
        h.engine.refreshSystemStatus(); testScheduler.runCurrent()
        assertEquals(1, launcher.starts)
        assertEquals(CollectionMode.ContinuousSharing, h.engine.state.value.mode)
        // Leaving the app now keeps sharing.
        h.foreground.set(false); testScheduler.runCurrent()
        assertEquals(CollectionMode.ContinuousSharing, h.engine.state.value.mode)
        assertEquals(1, launcher.starts)
    }

    @Test
    fun `each point carries the phone's battery for the people who may see it, and none when the phone cannot say`() = runTest(StandardTestDispatcher()) {
        val h = harness()
        h.settings.update(on()); h.api.given = listOf(grant()); h.service.start(); h.service.refreshVisibility(); testScheduler.runCurrent()
        h.situation.level = 84; h.situation.plugged = true
        h.provider.fixes.emit(fix(t0)); testScheduler.runCurrent()
        val first = h.api.published.single().points.single()
        assertEquals(84, first.batteryPercent); assertEquals(true, first.charging)
        h.situation.level = null; h.situation.plugged = null
        now = t0.plusSeconds(700)
        h.provider.fixes.emit(fix(t0.plusSeconds(700), metersNorth(home, 500.0))); testScheduler.runCurrent()
        assertEquals(null, h.api.published.last().points.single().batteryPercent)
    }
}
