package com.cirava.app.data.location.cloud

import com.cirava.app.data.identity.ApiResult
import com.cirava.app.data.identity.SessionAccess
import com.cirava.app.data.location.DeviceLocationRepository
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.CircleRepository
import com.cirava.app.domain.circle.MembershipState
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AccountOutcome
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.location.CollectionMode
import com.cirava.app.domain.location.EnginePhase
import com.cirava.app.domain.location.LocationPermissionStatus
import com.cirava.app.domain.location.LocationPrecision
import com.cirava.app.domain.location.LocationSample
import com.cirava.app.domain.location.cloud.LocationPowerPolicy
import com.cirava.app.domain.location.cloud.LocationPublicationState
import com.cirava.app.domain.location.cloud.MovementClassifier
import com.cirava.app.domain.location.cloud.PauseReason
import com.cirava.app.domain.location.cloud.PublishedPoint
import com.cirava.app.domain.location.cloud.PublishingMode
import com.cirava.app.domain.location.cloud.RemoteLocationUnavailableReason
import com.cirava.app.domain.location.cloud.RemoteLocationUploadPolicy
import com.cirava.app.domain.location.cloud.SkipReason
import com.cirava.app.domain.location.cloud.UploadDecision
import com.cirava.app.domain.location.cloud.UploadSituation
import com.cirava.app.domain.location.share.LocationShareGrant
import com.cirava.app.domain.notification.AppForegroundState
import com.cirava.contract.v1.LocationPointDto
import com.cirava.contract.v1.PublishLocationRequest
import com.cirava.contract.v1.RealtimeModes
import com.cirava.contract.v1.RealtimeServerFrame
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.time.Clock
import java.time.Instant
import java.util.Optional
import javax.inject.Inject
import javax.inject.Singleton

/** Where the backend is, for the one thing that needs the raw address: the WebSocket URL. Null when no backend is configured. */
data class BackendEndpoint(val baseUrl: String?)

/** A grant this person gave, as the server holds it: what "sharing with Family" actually rests on. */
/** Who may see whom, as the server last answered (docs/adr/0038). Read by screens that show sharing outside the location screen. */
interface ServerGrantSource {
    val givenGrants: StateFlow<GivenGrants?>
    /** For builds without a location service: nothing known, so callers fall back to what they had. */
    object None : ServerGrantSource { override val givenGrants: StateFlow<GivenGrants?> = kotlinx.coroutines.flow.MutableStateFlow(null) }
}

data class GivenGrants(val given: List<LocationShareGrant>, val received: List<LocationShareGrant>, val fetchedAt: Instant)

/**
 * The orchestrator of the location cloud on the phone (docs/adr/0038 §80). Two loops:
 *
 * **Publishing** — runs only while there is a session, the person's decision is Enabled
 * (docs/adr/0054: kept per account across restarts), the server holds at least one live
 * grant they gave, and a provider can deliver. Asks the
 * engine for collection (foreground, or continuous through the foreground service),
 * runs every fix through [RemoteLocationUploadPolicy], sends what is material with a
 * per-device sequence, keeps at most one point while offline, and stops the instant
 * any condition goes — sign-out included, where it also asks the server to withdraw the
 * point. Never starts because the app launched.
 *
 * **Viewing** — for the circles this person is in, while the app is in front: a snapshot
 * first, then either the realtime stream (websocket mode) or a polling loop against the
 * snapshot's version (poll mode, what the free-tier deployment runs), with bounded
 * backoff. Visibility frames drop a member now; membership changes forget a circle.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Singleton
class LocationCloudService(
    private val identity: IdentityRepository,
    private val session: SessionAccess,
    api: Optional<RemoteLocationApi>,
    private val engine: DeviceLocationRepository,
    private val circles: CircleRepository,
    private val settings: LocationSharingSettings,
    private val situationSource: DeviceSituationSource,
    private val foreground: AppForegroundState,
    private val remote: RemoteLocationRepository,
    private val continuous: ContinuousSharingController,
    private val endpoint: BackendEndpoint,
    private val clock: Clock,
    private val scope: CoroutineScope,
    private val uploadPolicy: RemoteLocationUploadPolicy = RemoteLocationUploadPolicy.InitialDefaults,
    private val powerPolicy: LocationPowerPolicy = LocationPowerPolicy.InitialDefaults,
    private val realtimeFactory: (String) -> RealtimeLocationDataSource = { RealtimeLocationDataSource(it) },
    /** Push wake-ups about a circle (docs/adr/0036): a grant given, ended or expired refreshes what this phone knows. */
    private val wakeUps: kotlinx.coroutines.flow.Flow<com.cirava.app.domain.notification.PushWakeUp> = kotlinx.coroutines.flow.emptyFlow(),
    /** What to do with a wake-up that came over the open connection instead of as a push (2026-11-24). */
    private val onLiveWakeUp: suspend (com.cirava.app.domain.notification.PushWakeUp) -> Unit = {},
    /** Sharing is on but cannot restart by itself: offer a tap (docs/adr/0054). */
    private val resumeNotice: SharingResumeNotice = SharingResumeNotice.None,
    /** How often grants are re-read while Cirava is not in front but the person shares (docs/adr/0054). */
    private val backgroundGrantRefreshMillis: Long = 15 * 60_000L,
    /** The publish sequence, kept across restarts so the server never mistakes a new point for a retry. */
    private val sequences: PublishSequenceStore = MemoryPublishSequenceStore()
) : ServerGrantSource {
    /** Hilt does not read Kotlin defaults: the production graph gets the initial policies, the real WebSocket and the real wake-ups. */
    @Inject
    constructor(
        identity: IdentityRepository, session: SessionAccess, api: Optional<RemoteLocationApi>, engine: DeviceLocationRepository, circles: CircleRepository,
        settings: LocationSharingSettings, situationSource: DeviceSituationSource, foreground: AppForegroundState, remote: RemoteLocationRepository,
        continuous: ContinuousSharingController, endpoint: BackendEndpoint, clock: Clock, scope: CoroutineScope, push: com.cirava.app.domain.notification.RemotePushDelivery,
        resumeNotice: AndroidSharingResumeNotice, sequences: PrefsPublishSequenceStore
    ) : this(identity, session, api, engine, circles, settings, situationSource, foreground, remote, continuous, endpoint, clock, scope, RemoteLocationUploadPolicy.InitialDefaults, LocationPowerPolicy.InitialDefaults, { RealtimeLocationDataSource(it) }, push.wakeUps, { push.deliver(it) }, resumeNotice, 15 * 60_000L, sequences)

    private val api: RemoteLocationApi? = api.orElse(null)

    private val publication = MutableStateFlow<LocationPublicationState>(LocationPublicationState.NotSharing)
    val publicationState: StateFlow<LocationPublicationState> = publication.asStateFlow()

    private val grants = MutableStateFlow<GivenGrants?>(null)
    override val givenGrants: StateFlow<GivenGrants?> = grants.asStateFlow()

    private val realtimeState = MutableStateFlow<RealtimeState>(RealtimeState.Disconnected)
    val realtime: StateFlow<RealtimeState> = realtimeState.asStateFlow()

    /**
     * Planner changes seen on the **same** socket (docs/adr/0044). Cirava has one realtime stack;
     * the planner rides it rather than opening a second connection, which is the difference between
     * a feature and a battery complaint. The signal carries a kind and an id, never the object.
     */
    private val plannerChangeFlow = kotlinx.coroutines.flow.MutableSharedFlow<com.cirava.app.domain.planner.PlannerChange>(extraBufferCapacity = 64)
    val plannerChanges: kotlinx.coroutines.flow.Flow<com.cirava.app.domain.planner.PlannerChange> = plannerChangeFlow

    /**
     * Conversation changes on the **same** socket (docs/adr/0045). The third feature to ride it, for
     * the same reason as the second: Cirava has one realtime stack, and a second connection would be
     * a battery complaint rather than a feature. The signal carries a kind, a sequence and an id —
     * never a message body, which is read afterwards through the authorized endpoint.
     */
    private val messagingChangeFlow = kotlinx.coroutines.flow.MutableSharedFlow<com.cirava.app.domain.messaging.MessagingChange>(extraBufferCapacity = 128)
    val messagingChanges: kotlinx.coroutines.flow.Flow<com.cirava.app.domain.messaging.MessagingChange> = messagingChangeFlow

    /**
     * Calls on the **same** socket (docs/adr/0050), and on a push when the socket is asleep: "call X:
     * something happened". The phone then reads the call through the authorized route.
     */
    private val callSignalFlow = kotlinx.coroutines.flow.MutableSharedFlow<com.cirava.app.domain.calls.CallSignal>(extraBufferCapacity = 32)
    val callSignals: kotlinx.coroutines.flow.Flow<com.cirava.app.domain.calls.CallSignal> = callSignalFlow
    private var realtimeMode: String = RealtimeModes.POLL
    val mode: String get() = realtimeMode

    private var started = false
    /** Whose points the publishing loop is sending now; the sequence is kept per account. */
    private var publishingAccount: AccountId? = null
    private var lastPublished: PublishedPoint? = null
    private var pending: LocationSample? = null

    fun start() {
        if (started) return
        started = true
        // The person's choices are kept per account: whoever is signed in is whose choices apply. Bound before the
        // loops read them; signed out shows the private defaults and writes nothing.
        settings.bind(currentAccount())
        scope.launch { identity.sessionState.map { (it as? SessionState.Authenticated)?.session?.accountId }.distinctUntilChanged().collect { settings.bind(it) } }
        val api = api ?: return
        scope.launch { publishingLoop(api) }
        scope.launch { viewingLoop(api, endpoint.baseUrl) }
        scope.launch { visibilityLoop(api) }
        // A wake-up about a circle: grants may have changed on the server (given to me, ended, expired) — re-read them,
        // and re-read that circle's picture so a viewer sees a new share without waiting for the poll.
        scope.launch {
            wakeUps.collect { w ->
                if (w.targetType != com.cirava.contract.v1.PushKeys.TARGET_CIRCLE) return@collect
                refreshVisibility(api)
                if (identity.sessionState.value is SessionState.Authenticated) snapshot(api, CircleId(w.targetId))
                // Messages and calls are read by their own wake-up handlers (PushHandlers), inside the
                // window the platform grants and whether or not anything is collecting here yet.
            }
        }
    }

    // ---- who I share with (server truth) ---------------------------------------------------------------------------

    private suspend fun refreshVisibility(api: RemoteLocationApi): Boolean {
        val r = session.withAccess { api.visibility(it) }
        if (r is AccountOutcome.Ok) {
            grants.value = GivenGrants(r.value.given.map { it.toGrant() }, r.value.received.map { it.toGrant() }, r.value.serverTime)
            return true
        }
        return false
    }

    suspend fun refreshVisibility(): Boolean = api?.let { refreshVisibility(it) } ?: false

    private suspend fun visibilityLoop(api: RemoteLocationApi) {
        combine(identity.sessionState, foreground.isForeground, settings.settings) { s, f, set -> Triple((s as? SessionState.Authenticated)?.session?.accountId, f, set.enabled) }.distinctUntilChanged().collectLatest { (account, inFront, sharing) ->
            if (account == null) { grants.value = null; return@collectLatest }
            remote.bind(account)
            if (inFront) { refreshVisibility(api); while (true) { delay(60_000); refreshVisibility(api) } }
            // Not in front, but the person shares (docs/adr/0054): a process started in the background must learn whether
            // anybody may see them before it can publish, and must notice a grant that ended. Rarely: once, then every 15 minutes.
            else if (sharing) { refreshVisibility(api); while (true) { delay(backgroundGrantRefreshMillis); refreshVisibility(api) } }
        }
    }

    // ---- publishing ---------------------------------------------------------------------------------------------------

    private suspend fun publishingLoop(api: RemoteLocationApi) {
        val wants = combine(identity.sessionState, settings.settings, grants, foreground.isForeground, continuous.running) { s, set, g, fg, running ->
            val account = (s as? SessionState.Authenticated)?.session?.accountId
            Wants(account, if (account == null) SharingDecision.NotConfigured else set.decision, set.precision, set.continuous, g?.given?.isNotEmpty() == true, fg, running)
        }.distinctUntilChanged()
        var previousAccount: AccountId? = null
        wants.collectLatest { w ->
            if (w.account == null) {
                // Session ended: stop collecting, forget the sequence and the cache. The person's decision is kept for
                // their next sign-in (docs/adr/0054); the binder already shows the private defaults while signed out.
                engine.requestMode(DEMAND, CollectionMode.Idle)
                continuous.stop()
                resumeNotice.cancel()
                if (previousAccount != null) { remote.clear(); lastPublished = null; pending = null }
                previousAccount = null
                publication.value = LocationPublicationState.NotSharing
                return@collectLatest
            }
            previousAccount = w.account
            publishingAccount = w.account
            if (w.decision != SharingDecision.Enabled) {
                engine.requestMode(DEMAND, CollectionMode.Idle); continuous.stop(); resumeNotice.cancel()
                publication.value = if (w.decision == SharingDecision.Paused) LocationPublicationState.PausedByYou else LocationPublicationState.NotChosen
                return@collectLatest
            }
            if (!w.hasGrants) { engine.requestMode(DEMAND, CollectionMode.Idle); continuous.stop(); resumeNotice.cancel(); publication.value = LocationPublicationState.Revoked; return@collectLatest }
            val mode = if (w.continuous && continuous.start()) CollectionMode.ContinuousSharing else if (w.foreground) CollectionMode.ForegroundUse else CollectionMode.Idle
            if (mode == CollectionMode.Idle) {
                engine.requestMode(DEMAND, CollectionMode.Idle)
                // Continuous sharing is on but could not start from here (docs/adr/0054): offer a tap, and say what is missing.
                if (w.continuous) resumeNotice.show()
                val reason = if (w.continuous && !continuous.canStartInBackground()) PauseReason.BackgroundPermissionRequired else PauseReason.NoFix
                publication.value = LocationPublicationState.Paused(reason, lastPublished?.capturedAt)
                return@collectLatest
            }
            resumeNotice.cancel()
            engine.requestMode(DEMAND, mode)
            publication.value = LocationPublicationState.Preparing
            val publishingMode = if (mode == CollectionMode.ContinuousSharing) PublishingMode.Continuous else PublishingMode.Foreground
            try {
                combine(engine.state, situationSource.situation(w.account, w.precision, w.foreground)) { s, sit -> s to sit }.collect { (state, situation) ->
                    if (mode == CollectionMode.ContinuousSharing) {
                        val movement = state.latest?.let { MovementClassifier.classify(it, lastPublished) } ?: com.cirava.app.domain.location.cloud.MovementClass.Stationary
                        engine.setContinuousPlan(powerPolicy.plan(mode, state.system.permission.accuracyMode, movement, situation))
                    }
                    // Continuous sharing was wanted but its service could not start (location was not allowed yet). Once the
                    // person allows it, start it now, while Cirava is in front (two phones, 2026-11-28: it stayed "while the
                    // app is open" after the permission came back, and leaving the app stopped sharing). The service's
                    // running state re-runs this loop in continuous mode; the controller ignores a second start.
                    if (w.continuous && mode != CollectionMode.ContinuousSharing && w.foreground && state.system.permission != LocationPermissionStatus.NotGranted) continuous.start()
                    val latest = state.latest
                    when {
                        state.system.permission == LocationPermissionStatus.NotGranted -> publication.value = LocationPublicationState.Paused(PauseReason.PermissionRestricted, lastPublished?.capturedAt)
                        !state.system.servicesEnabled -> publication.value = LocationPublicationState.Paused(PauseReason.ServicesDisabled, lastPublished?.capturedAt)
                        state.phase is EnginePhase.ProviderUnavailable || latest == null || state.latestIsLastKnown -> if (publication.value !is LocationPublicationState.Sharing) publication.value = LocationPublicationState.Preparing
                        else -> consider(api, latest, situation, publishingMode)
                    }
                }
            } finally {
                engine.requestMode(DEMAND, CollectionMode.Idle)
                engine.setContinuousPlan(null)
            }
        }
    }

    private data class Wants(val account: AccountId?, val decision: SharingDecision, val precision: LocationPrecision, val continuous: Boolean, val hasGrants: Boolean, val foreground: Boolean, val serviceRunning: Boolean)

    private suspend fun consider(api: RemoteLocationApi, sample: LocationSample, situation: UploadSituation, mode: PublishingMode) {
        // Coalesce: while offline or too soon, keep the single best candidate rather than a queue.
        pending = pending?.let { uploadPolicy.betterOf(it, sample) } ?: sample
        val candidate = pending ?: return
        when (val d = uploadPolicy.decide(candidate, lastPublished, situation, clock.instant())) {
            is UploadDecision.Publish -> send(api, candidate, situation.sharingPrecision, mode)
            is UploadDecision.Skip -> when (d.reason) {
                SkipReason.Offline -> publication.value = LocationPublicationState.Paused(PauseReason.Offline, lastPublished?.capturedAt)
                SkipReason.NotNewer -> pending = null
                else -> Unit
            }
        }
    }

    private suspend fun send(api: RemoteLocationApi, sample: LocationSample, precision: LocationPrecision, mode: PublishingMode) {
        // The OS decides the ceiling: approximate permission is never sent as precise, whatever the switch says.
        val effective = if (sample.accuracyMode == com.cirava.app.domain.location.LocationAccuracyMode.Precise) precision else LocationPrecision.Approximate
        val seq = sequences.next(publishingAccount ?: return)
        // The activity this phone concluded from its own samples (docs/adr/0046). Classified here
        // rather than on the server because this is where the whole stream is — the cadence, the
        // accuracy, and the samples the upload policy coalesced away — and because deriving a new
        // inference server-side from a position would be a new use of data consented to for a
        // different question. The reading is only ever as good as the samples that reached it, which
        // `ActivityPolicy` says plainly rather than hiding.
        val reading = classify(sample)
        val point = LocationPointDto(
            seq, sample.coordinate.latitude, sample.coordinate.longitude, sample.capturedAt, sample.accuracyMeters,
            sample.source.name, effective.name, sample.mocked, sample.speedMps, sample.bearingDegrees,
            // Omitted rather than sent as Unknown: "could not classify" is the absence of a claim, and
            // the server keeps the last real one instead of being told to forget it.
            activity = reading?.kind?.takeIf { it != com.cirava.app.domain.activity.ActivityKind.Unknown }?.name,
            activityCertainty = reading?.takeIf { it.kind != com.cirava.app.domain.activity.ActivityKind.Unknown }?.certainty?.name,
            // Seen by the same people as the position, nobody else (2026-11-29).
            batteryPercent = situationSource.batteryPercent(),
            charging = situationSource.charging()
        )
        when (val r = session.withAccess { api.publish(it, PublishLocationRequest(listOf(point))) }) {
            is AccountOutcome.Ok -> {
                pending = null
                // "Accepted" is not enough: the server also answers so for a sequence it took as a retry and did not store.
                // Sharing is claimed only when its latest point is this one (or newer).
                val stored = r.value.latestCapturedAt?.let { !it.isBefore(sample.capturedAt) } ?: false
                if (seq in r.value.accepted && stored) {
                    lastPublished = PublishedPoint(sample.coordinate, sample.capturedAt, sample.accuracyMeters)
                    publication.value = LocationPublicationState.Sharing(sample.capturedAt, mode)
                } else publication.value = LocationPublicationState.Paused(PauseReason.NoFix, lastPublished?.capturedAt) // rejected: the next fix tries again
            }
            AccountOutcome.Offline -> publication.value = LocationPublicationState.Paused(PauseReason.Offline, lastPublished?.capturedAt)
            AccountOutcome.SignedOut -> publication.value = LocationPublicationState.Unavailable(RemoteLocationUnavailableReason.SessionEnded)
            is AccountOutcome.Failed -> publication.value = if (r.message.contains("RateLimited")) LocationPublicationState.Paused(PauseReason.RateLimited, lastPublished?.capturedAt) else LocationPublicationState.Unavailable(RemoteLocationUnavailableReason.ServerUnavailable)
        }
    }

    // ---- activity (docs/adr/0046) -------------------------------------------------------------------------------------

    /**
     * The hysteresis state, carried between samples. A field rather than a parameter because the rule
     * needs the previous reading and this is the one object that lives as long as the publishing loop.
     */
    private var activityState: com.cirava.app.domain.activity.ActivityState? = null

    /** The last reading, for the local UI: the phone can say what it thinks without asking the server. */
    private val currentActivity = MutableStateFlow<com.cirava.app.domain.activity.ActivityReading?>(null)
    val activity: StateFlow<com.cirava.app.domain.activity.ActivityReading?> = currentActivity.asStateFlow()

    /**
     * Reads one sample into an activity, or null while the model will not commit to one.
     *
     * Transitions are published to [activityTransitions] rather than returned, because a transition is
     * worth telling somebody about and a reading is only worth showing — and a caller that conflated
     * them would send a fact per sample, which is exactly what the hysteresis exists to prevent.
     */
    private fun classify(sample: LocationSample): com.cirava.app.domain.activity.ActivityReading? {
        val now = clock.instant()
        val evidence = com.cirava.app.domain.driving.DrivingEvidence.from(sample, com.cirava.app.domain.driving.MovementPolicy.InitialDefaults)
        val state = activityState ?: com.cirava.app.domain.activity.ActivityState.start(now)
        val advance = activityPolicy.advance(state, evidence, now)
        activityState = advance.state
        currentActivity.value = advance.state.current
        advance.transition?.let { activityTransitions.tryEmit(it) }
        return advance.state.current
    }

    /**
     * Adopted changes, for whoever turns them into facts. A replay buffer of one so a collector that
     * arrives a moment late still sees the current change; `tryEmit` so a slow collector can never
     * stall the publishing loop, because a missed transition costs an automation and a stalled upload
     * costs the person's live location.
     */
    private val activityTransitions = kotlinx.coroutines.flow.MutableSharedFlow<com.cirava.app.domain.activity.ActivityTransition>(replay = 1, extraBufferCapacity = 8)
    val transitions: kotlinx.coroutines.flow.SharedFlow<com.cirava.app.domain.activity.ActivityTransition> = activityTransitions

    private val activityPolicy = com.cirava.app.domain.activity.ActivityPolicy.InitialDefaults

    /**
     * The person's pause (the Stop button, the switch, Stop in the notification): the decision becomes Paused and stays
     * so across restarts until they turn sharing back on (docs/adr/0054). The server withdraws the point it holds, so
     * nobody is shown a position the person no longer stands behind. Their continuous and precision choices are kept
     * for when they resume. Grants are not touched: who may see them is unchanged, and nothing is sent.
     */
    suspend fun stopSharing() {
        settings.update { it.copy(decision = SharingDecision.Paused) }
        continuous.stop()
        resumeNotice.cancel()
        api?.let { session.withAccess { a -> it.stopPublishing(a) } }
        lastPublished = null; pending = null
        // The activity goes with the position. Keeping a reading after the person withdrew what it was
        // derived from would be a claim they stopped standing behind.
        activityState = null; currentActivity.value = null
    }

    /**
     * After a reboot or an update (docs/adr/0054), from [SharingRestartReceiver], inside the window Android gives a boot
     * receiver: for a person signed in whose decision is Enabled with continuous sharing on, read the grants and start
     * the service if Android allows it from here; otherwise offer *Tap to resume*. Nothing at all for anyone else.
     */
    suspend fun recoverAfterRestart() {
        val account = (identity.awaitSessionState() as? SessionState.Authenticated)?.session?.accountId ?: return
        settings.bind(account)
        val s = settings.settings.value
        if (!s.enabled || !s.continuous) return
        val api = api ?: return
        if (!refreshVisibility(api) || grants.value?.given.isNullOrEmpty()) return
        if (!continuous.start()) resumeNotice.show()
    }

    private fun currentAccount(): AccountId? = (identity.sessionState.value as? SessionState.Authenticated)?.session?.accountId

    // ---- viewing ------------------------------------------------------------------------------------------------------

    private suspend fun viewingLoop(api: RemoteLocationApi, realtimeUrl: String?) {
        val followed = identity.sessionState.flatMapLatest { s ->
            val account = (s as? SessionState.Authenticated)?.session?.accountId
            if (account == null) kotlinx.coroutines.flow.flowOf(emptySet()) else circles.observeCirclesFor(account).map { list -> list.map { it.id }.toSet() }
        }
        combine(followed, foreground.isForeground, identity.sessionState.map { it is SessionState.Authenticated }) { ids, fg, signedIn -> Triple(ids, fg, signedIn) }.distinctUntilChanged().collectLatest { (ids, inFront, signedIn) ->
            if (!signedIn) { realtimeState.value = RealtimeState.Disconnected; return@collectLatest }
            remote.state.value.keys.filter { it !in ids }.forEach { remote.forget(it) }
            if (!inFront || ids.isEmpty()) { realtimeState.value = RealtimeState.Disconnected; return@collectLatest }
            (api.realtimeMode() as? ApiResult.Ok)?.value?.let { realtimeMode = it }
            ids.forEach { snapshot(api, it) }
            if (realtimeMode == RealtimeModes.WEBSOCKET && realtimeUrl != null) streamLoop(api, realtimeUrl, ids) else pollLoop(api, ids)
        }
    }

    /** [member]'s recent trail in [circleId], decided by the server under the same grant as the map (2026-11-29). */
    suspend fun history(circleId: CircleId, member: AccountId): com.cirava.app.domain.identity.AccountOutcome<com.cirava.contract.v1.MemberHistoryResponse> {
        val api = api ?: return com.cirava.app.domain.identity.AccountOutcome.Offline
        return session.withAccess { api.history(it, circleId.value, member.value) }
    }

    private suspend fun snapshot(api: RemoteLocationApi, circleId: CircleId) {
        val etag = remote.state.value[circleId]?.etag
        when (val r = session.withAccess { api.snapshot(it, circleId.value, etag) }) {
            is AccountOutcome.Ok -> when (val s = r.value) {
                is SnapshotResult.Changed -> remote.applySnapshot(s.response, s.etag)
                SnapshotResult.NotModified -> remote.confirmUnchanged(circleId)
            }
            AccountOutcome.Offline -> remote.markProblem(circleId, RemoteLocationUnavailableReason.Offline)
            AccountOutcome.SignedOut -> remote.markProblem(circleId, RemoteLocationUnavailableReason.SessionEnded)
            is AccountOutcome.Failed -> remote.markProblem(circleId, if (r.message.contains("RateLimited")) RemoteLocationUnavailableReason.RateLimited else if (r.message.contains("Forbidden") || r.message.contains("can't")) RemoteLocationUnavailableReason.NotAuthorized else RemoteLocationUnavailableReason.ServerUnavailable)
        }
    }

    /** When a held-back point last made this phone ask for a snapshot, per circle: at most one ask every 30 s. */
    private val rechecked = mutableMapOf<CircleId, Long>()

    private suspend fun recheck(api: RemoteLocationApi, circleId: CircleId) {
        val now = clock.millis()
        if ((rechecked[circleId] ?: Long.MIN_VALUE / 2) > now - 30_000) return
        rechecked[circleId] = now
        snapshot(api, circleId)
    }

    private suspend fun pollLoop(api: RemoteLocationApi, ids: Set<CircleId>) {
        while (true) { delay(POLL_MILLIS); ids.forEach { snapshot(api, it) } }
    }

    private suspend fun streamLoop(api: RemoteLocationApi, url: String, ids: Set<CircleId>) {
        val backoff = RealtimeBackoff()
        while (true) {
            val token = (session.withAccess { ApiResult.Ok(it.expose()) } as? AccountOutcome.Ok)?.value ?: return
            val source = realtimeFactory(url)
            val relay = scope.launch {
                source.frames.collect { f ->
                    when (f) {
                        // Held back for a member whose sharing had ended here: the server's snapshot decides whether it is back.
                        is RealtimeServerFrame.Location -> if (!remote.applyEvent(f)) recheck(api, CircleId(f.circleId))
                        is RealtimeServerFrame.Visibility -> { remote.applyVisibility(f); if (f.state == "Granted") snapshot(api, CircleId(f.circleId)) }
                        is RealtimeServerFrame.Subscribed -> { val held = remote.state.value[CircleId(f.circleId)]?.version; if (held != f.version) snapshot(api, CircleId(f.circleId)) }
                        is RealtimeServerFrame.Planner -> plannerChangeFlow.tryEmit(
                            com.cirava.app.domain.planner.PlannerChange(CircleId(f.circleId), f.kind, f.id)
                        )
                        is RealtimeServerFrame.Messaging -> messagingChangeFlow.tryEmit(
                            com.cirava.app.domain.messaging.MessagingChange(com.cirava.app.domain.messaging.ConversationId(f.conversationId), f.kind, f.sequence, f.id)
                        )
                        // Its own coroutine: the reads it starts must not hold up the next frame.
                        is RealtimeServerFrame.WakeUp -> scope.launch { onLiveWakeUp(com.cirava.app.domain.notification.PushWakeUp(f.eventId, f.targetType, f.targetId)) }
                        is RealtimeServerFrame.Call -> callSignalFlow.tryEmit(com.cirava.app.domain.calls.CallSignal(f.callId, f.event))
                        else -> Unit
                    }
                }
            }
            val connectedAt = clock.instant()
            var giveUp = false
            try {
                source.connect(token, ids.map { it.value })
                source.state.collect { st ->
                    realtimeState.value = st
                    when (st) {
                        is RealtimeState.Connected -> backoff.reset()
                        // The server ended it for a reason no reconnect fixes; the session loop restarts us when the session does.
                        is RealtimeState.Closed -> if (st.reason == "SessionEnded" || st.reason == "Unauthorized") { giveUp = true; throw Reconnect() }
                        else -> Unit
                    }
                    // The first value seen is Connecting (connect() ran before this collect); any Disconnected after it is a failure.
                    if (st is RealtimeState.Disconnected) throw Reconnect()
                }
            } catch (e: Reconnect) {
                backoff.connectedFor(java.time.Duration.between(connectedAt, clock.instant()).toMillis())
            } finally {
                relay.cancel(); source.disconnect()
            }
            if (giveUp) return
            val wait = backoff.next()
            realtimeState.value = RealtimeState.Disconnected
            delay(wait)
            // Whatever was missed while disconnected is repaired by the snapshot before the stream resumes.
            ids.forEach { snapshot(api, it) }
        }
    }

    private class Reconnect : RuntimeException()

    companion object {
        const val DEMAND = "cloud"
        const val POLL_MILLIS = 10_000L
        private fun com.cirava.contract.v1.LocationGrantDto.toGrant() = LocationShareGrant(
            com.cirava.app.domain.location.share.GrantId(grantId), AccountId(granter), AccountId(recipient), CircleId(circleId),
            com.cirava.app.domain.location.share.LocationShareScope.valueOf(scope), createdAt, expiresAt, com.cirava.app.domain.location.share.GrantState.valueOf(state), revokedAt
        )
    }
}
