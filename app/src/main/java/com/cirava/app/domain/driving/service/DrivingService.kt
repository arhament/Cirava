package com.cirava.app.domain.driving.service

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.driving.DrivingPresenceGateway
import com.cirava.app.domain.driving.MemberDriving
import com.cirava.app.domain.circle.CircleLifecyclePolicy
import com.cirava.app.domain.circle.CircleRepository
import com.cirava.app.domain.circle.MembershipState
import com.cirava.app.domain.driving.DeviceInteractionSource
import com.cirava.app.domain.driving.DrivingAbandonPolicy
import com.cirava.app.domain.driving.DrivingAssessment
import com.cirava.app.domain.driving.DrivingError
import com.cirava.app.domain.driving.DrivingEvent
import com.cirava.app.domain.driving.DrivingEvidence
import com.cirava.app.domain.driving.DrivingEvidencePolicy
import com.cirava.app.domain.driving.DrivingGrantId
import com.cirava.app.domain.driving.DrivingGrantPolicy
import com.cirava.app.domain.driving.DrivingGrantState
import com.cirava.app.domain.driving.DrivingOutcome
import com.cirava.app.domain.driving.DrivingPreferences
import com.cirava.app.domain.driving.DrivingRecord
import com.cirava.app.domain.driving.DrivingRepository
import com.cirava.app.domain.driving.DrivingSession
import com.cirava.app.domain.driving.DrivingSessionId
import com.cirava.app.domain.driving.DrivingSessionState
import com.cirava.app.domain.driving.DrivingSessionTransitions
import com.cirava.app.domain.driving.DrivingShareGrant
import com.cirava.app.domain.driving.DrivingStartMode
import com.cirava.app.domain.driving.DrivingStorageException
import com.cirava.app.domain.driving.DrivingStoreStatus
import com.cirava.app.domain.driving.EvidenceSummary
import com.cirava.app.domain.driving.InteractionKind
import com.cirava.app.domain.driving.InteractionSummary
import com.cirava.app.domain.driving.MovementLevel
import com.cirava.app.domain.driving.MovementPolicy
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.FreshnessPolicy
import com.cirava.app.domain.location.LocationRepository
import com.cirava.app.domain.location.LocationSample
import com.cirava.app.domain.notification.AppForegroundState
import com.cirava.app.domain.permission.Action
import com.cirava.app.domain.permission.AuthorizationContext
import com.cirava.app.domain.permission.Decision
import com.cirava.app.domain.permission.DenialReason
import com.cirava.app.domain.permission.PermissionEvaluator
import com.cirava.app.domain.permission.Resource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Every driving mutation and the one read behind the screens.
 *
 * - **Sessions** are the person's own record: start, end and view need one fact —
 *   the actor is the subject. There is no circle on a session, so no circle rule
 *   applies to it (docs/adr/0023).
 * - **Evidence** is observed only while a session is active *and* the existing
 *   location engine is collecting (the driving screen is visible): each sample is read
 *   as [DrivingEvidence], kept in a short in-memory window for the assessment, and
 *   folded into the session's [EvidenceSummary]. No sample is persisted (docs/adr/0025).
 *   The summary is persisted at most every [EVIDENCE_FLUSH_INTERVAL], and always when
 *   the session ends, is abandoned, or the app leaves the foreground — a keystore write
 *   per fix would be a battery and flash cost for a count nobody reads that often. Every
 *   read overlays the unflushed summary, so the screen is never behind.
 * - **Interactions** are counted from [DeviceInteractionSource] only while a session
 *   is active and the preference allows; the source is collected exactly then (the
 *   screen receiver does not exist while awareness is off) and cancelled at the end —
 *   the registration is symmetric by construction (docs/adr/0026).
 * - **Abandonment** is evaluated on reads and the foreground, never scheduled.
 * - Observation is attached and detached only under the service mutex, so a foreground
 *   re-attach and a start can never race into two observers.
 * - **Sharing** is a circle-scoped grant checked by the same evaluator as location
 *   (`ViewDriving`), role-blind.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Singleton
class DrivingService @Inject constructor(
    private val repository: DrivingRepository,
    private val circles: CircleRepository,
    private val location: LocationRepository,
    private val interactions: DeviceInteractionSource,
    private val foreground: AppForegroundState,
    private val freshness: FreshnessPolicy,
    private val movement: MovementPolicy,
    private val evidencePolicy: DrivingEvidencePolicy,
    private val abandonPolicy: DrivingAbandonPolicy,
    private val clock: Clock,
    private val scope: CoroutineScope,
    /** Driving mode across phones (2026-10-31). Empty with no backend: then nobody else's phone is told, and the screen says so. */
    private val presence: java.util.Optional<DrivingPresenceGateway> = java.util.Optional.empty()
) {
    private val mutex = Mutex()
    private val publishing = Mutex()

    /** Whether other phones can be told at all on this build. */
    val reachesOtherPhones: Boolean get() = presence.isPresent

    /**
     * Tells the server this person's whole current state: the circle they share with, if any, and
     * whether they are driving. Null with no backend; false when the server could not be reached, so
     * the caller can say so. Serialised, and always the latest state, so two quick changes cannot land
     * out of order.
     */
    suspend fun publishPresence(actor: AccountId): Boolean? {
        val gateway = presence.orElse(null) ?: return null
        return publishing.withLock {
            val now = clock.instant()
            val record = current() ?: return@withLock false
            val active = record.sessions.firstOrNull { it.subject == actor && it.state == DrivingSessionState.Active }
            val grant = record.grants.firstOrNull { it.granter == actor && DrivingGrantPolicy.isEffective(it, now) }
            runCatching { gateway.publish(grant?.circleId, active != null, active?.startedAt) }.getOrDefault(false)
        }
    }

    /** Who in [circleId] lets it see their driving mode, from the server. Null when it could not be asked. */
    suspend fun circleDriving(circleId: CircleId): List<MemberDriving>? =
        presence.orElse(null)?.let { runCatching { it.circle(circleId) }.getOrNull() }
    private var started = false

    /** Guarded by [mutex]. */
    private var observing: Job? = null

    /** The active session's evidence summary not yet written to the store, with its id. Guarded by [mutex]. */
    private var pendingEvidence: Pair<DrivingSessionId, EvidenceSummary>? = null
    private var lastEvidenceFlushAt: Instant? = null

    private val windowMutable = MutableStateFlow<List<DrivingEvidence>>(emptyList())
    /** The recent evidence the assessment reads. In memory only; cleared when a session ends. */
    val window: StateFlow<List<DrivingEvidence>> = windowMutable.asStateFlow()

    /** Idempotent. Re-attaches observation to an active session found in the store and evaluates abandonment on the foreground. */
    fun start() {
        if (started) return
        started = true
        scope.launch {
            foreground.isForeground.collect { fg ->
                mutex.withLock {
                    val now = clock.instant()
                    if (fg) {
                        reconcileLocked(now)
                        // A session that survived process death has no observers yet.
                        if (activeSessionLocked() != null) attachObserversLocked()
                    } else {
                        // Leaving the app: whatever was observed is written now, not after the flush interval.
                        flushEvidenceLocked(now)
                    }
                }
            }
        }
    }

    suspend fun startSession(actor: AccountId): DrivingOutcome<DrivingSession> = mutex.withLock {
        val now = clock.instant()
        reconcileLocked(now)
        val record = current() ?: return DrivingOutcome.Err(DrivingError.StorageUnavailable)
        if (record.sessions.any { it.subject == actor && it.state == DrivingSessionState.Active }) return DrivingOutcome.Err(DrivingError.SessionAlreadyActive)
        val session = DrivingSession(DrivingSessionId(UUID.randomUUID().toString()), actor, DrivingStartMode.UserStarted, now)
        write { it.copy(sessions = it.sessions + session) }?.let { return it }
        // A new session starts its own flush cadence: its first fix is written at once.
        lastEvidenceFlushAt = null
        repository.appendEvent(DrivingEvent.SessionStarted(actor, now, session.id))
        attachObserversLocked()
        DrivingOutcome.Ok(session)
    }

    suspend fun endSession(actor: AccountId, id: DrivingSessionId): DrivingOutcome<DrivingSession> = mutex.withLock {
        val now = clock.instant()
        reconcileLocked(now)
        val session = current()?.sessions?.firstOrNull { it.id == id } ?: return DrivingOutcome.Err(DrivingError.SessionNotFound)
        if (session.subject != actor) return DrivingOutcome.Err(DrivingError.Denied(DenialReason.NotTheSubject))
        if (!DrivingSessionTransitions.canTransition(session.state, DrivingSessionState.Completed)) {
            return DrivingOutcome.Err(DrivingError.InvalidTransition(session.state, DrivingSessionState.Completed))
        }
        // The unflushed evidence goes into the same write as the end: the record never ends a session short of what was seen.
        val ended = withLiveEvidence(session).copy(state = DrivingSessionState.Completed, endedAt = now)
        write { r -> r.copy(sessions = r.sessions.map { if (it.id == id) ended else it }) }?.let { return it }
        clearPendingFor(id)
        repository.appendEvent(DrivingEvent.SessionEnded(actor, now, id, DrivingSessionState.Completed))
        detachObserversLocked()
        DrivingOutcome.Ok(ended)
    }

    /** Records abandonment for any active session idle beyond the policy. Idempotent. */
    suspend fun evaluate(now: Instant = clock.instant()) = mutex.withLock { reconcileLocked(now) }

    /** The person's own sessions (newest first) and the current assessment, after evaluating abandonment. */
    suspend fun visibleTo(account: AccountId): DrivingView = mutex.withLock {
        val now = clock.instant()
        reconcileLocked(now)
        val record = current() ?: return DrivingView(emptyList(), null, evidencePolicy.assess(null, emptyList(), now), null, DrivingPreferences.Default, now)
        val mine = record.sessions.filter { it.subject == account }.sortedByDescending { it.startedAt }.map(::withLiveEvidence)
        val active = mine.firstOrNull { it.state == DrivingSessionState.Active }
        val assessment = evidencePolicy.assess(active, windowMutable.value, now)
        val grant = record.grants.firstOrNull { it.granter == account && DrivingGrantPolicy.isEffective(it, now) }
        return DrivingView(mine, active, assessment, grant, record.preferences, now)
    }

    suspend fun setPreferences(actor: AccountId, transform: (DrivingPreferences) -> DrivingPreferences): DrivingOutcome<DrivingPreferences> = mutex.withLock {
        var next: DrivingPreferences? = null
        write { r -> r.copy(preferences = transform(r.preferences).also { next = it }) }?.let { return it }
        DrivingOutcome.Ok(next!!)
    }

    // ---- sharing --------------------------------------------------------------------------------

    /** "Let this circle see that I'm driving." One effective grant per person: granting another circle replaces it. */
    suspend fun share(actor: AccountId, circleId: CircleId, validFor: Duration? = null): DrivingOutcome<DrivingShareGrant> = mutex.withLock {
        val now = clock.instant()
        val circle = circles.getCircle(circleId) ?: return DrivingOutcome.Err(DrivingError.Denied(DenialReason.ResourceMismatch))
        if (!CircleLifecyclePolicy.isActive(circle, now)) return DrivingOutcome.Err(DrivingError.Denied(DenialReason.CircleNotActive))
        val mine = circles.getMembership(circleId, actor) ?: return DrivingOutcome.Err(DrivingError.Denied(DenialReason.NotAMember))
        if (mine.state != MembershipState.Active) return DrivingOutcome.Err(DrivingError.Denied(DenialReason.MembershipNotActive))
        val record = current() ?: return DrivingOutcome.Err(DrivingError.StorageUnavailable)
        record.grants.firstOrNull { it.granter == actor && it.circleId == circleId && DrivingGrantPolicy.isEffective(it, now) }?.let { return DrivingOutcome.Ok(it) }
        val grant = DrivingShareGrant(DrivingGrantId(UUID.randomUUID().toString()), actor, circleId, now, validFor?.let(now::plus))
        val superseded = record.grants.filter { it.granter == actor && DrivingGrantPolicy.isEffective(it, now) }
        write { r ->
            r.copy(grants = r.grants.map { g -> if (g in superseded) g.copy(state = DrivingGrantState.Revoked, revokedAt = now) else g } + grant)
        }?.let { return it }
        superseded.forEach { repository.appendEvent(DrivingEvent.ShareRevoked(actor, now, it.circleId, it.id)) }
        repository.appendEvent(DrivingEvent.ShareGranted(actor, now, circleId, grant.id))
        DrivingOutcome.Ok(grant)
    }

    /** Back to private. Only the granter revokes; no role does it for them. */
    suspend fun stopSharing(actor: AccountId): DrivingOutcome<Unit> = mutex.withLock {
        val now = clock.instant()
        val record = current() ?: return DrivingOutcome.Err(DrivingError.StorageUnavailable)
        val effective = record.grants.filter { it.granter == actor && DrivingGrantPolicy.isEffective(it, now) }
        if (effective.isEmpty()) return DrivingOutcome.Ok(Unit)
        write { r -> r.copy(grants = r.grants.map { g -> if (g in effective) g.copy(state = DrivingGrantState.Revoked, revokedAt = now) else g }) }?.let { return it }
        effective.forEach { repository.appendEvent(DrivingEvent.ShareRevoked(actor, now, it.circleId, it.id)) }
        DrivingOutcome.Ok(Unit)
    }

    /** May [subject] see whether [target] is driving, under [circleId], right now? The evaluator answers with its reason. */
    suspend fun authorizeView(subject: AccountId, target: AccountId, circleId: CircleId): Decision {
        val now = clock.instant()
        val circle = circles.getCircle(circleId) ?: return Decision.Denied(DenialReason.ResourceMismatch)
        // The latest grant for this pair, whatever its state, so a denial names why (revoked, expired) rather than "none".
        val grant = current()?.grants?.filter { it.granter == target && it.circleId == circleId }?.maxByOrNull { it.createdAt }
        val context = AuthorizationContext(
            circle = circle,
            subjectMembership = circles.getMembership(circleId, subject),
            targetMembership = circles.getMembership(circleId, target),
            now = now,
            drivingGrant = grant
        )
        return PermissionEvaluator.evaluate(subject, Action.ViewDriving, Resource.MemberResource(circleId, target), context)
    }

    /** The subject's effective grant right now, if any. */
    suspend fun effectiveShare(subject: AccountId, now: Instant = clock.instant()): DrivingShareGrant? =
        current()?.grants?.firstOrNull { it.granter == subject && DrivingGrantPolicy.isEffective(it, now) }

    /** The people a session's start/end may be told about: active members of the granted circle, minus the subject. */
    suspend fun audienceOf(subject: AccountId, now: Instant = clock.instant()): Set<AccountId> {
        val grant = current()?.grants?.firstOrNull { it.granter == subject && DrivingGrantPolicy.isEffective(it, now) } ?: return emptySet()
        val circle = circles.getCircle(grant.circleId) ?: return emptySet()
        if (!CircleLifecyclePolicy.isActive(circle, now)) return emptySet()
        val memberships = circles.getMemberships(grant.circleId)
        // The same rule the evaluator applies to a viewer: a subject who is no longer an active member has no audience there.
        if (memberships.none { it.accountId == subject && it.state == MembershipState.Active }) return emptySet()
        return memberships.filter { it.state == MembershipState.Active && it.accountId != subject }.map { it.accountId }.toSet()
    }

    // ---- observation ----------------------------------------------------------------------------

    /** Reads one sample as evidence into the window and the active session's summary. Public for tests; called by the location observer. */
    suspend fun recordSample(sample: LocationSample) = mutex.withLock {
        val now = clock.instant()
        val active = activeSessionLocked() ?: return@withLock
        val evidence = DrivingEvidence.from(sample, movement)
        val previous = windowMutable.value.lastOrNull()
        windowMutable.value = (windowMutable.value + evidence).filter { Duration.between(it.capturedAt, now) <= WINDOW }
        val usable = evidence.usableForCurrentState(now, freshness)
        val moving = usable && (evidence.level == MovementLevel.Sustained || evidence.level == MovementLevel.Elevated)
        val previousMoving = previous != null && previous.usableAsHistory && (previous.level == MovementLevel.Sustained || previous.level == MovementLevel.Elevated)
        val gap = previous?.let { Duration.between(it.capturedAt, evidence.capturedAt) } ?: Duration.ZERO
        val movingSeconds = if (moving && previousMoving && gap <= evidencePolicy.maxGap) gap.seconds else 0L
        val summary = withLiveEvidence(active).evidence.let { s ->
            s.copy(
                sampleCount = s.sampleCount + 1,
                usableSampleCount = s.usableSampleCount + if (usable) 1 else 0,
                movingSeconds = s.movingSeconds + movingSeconds,
                peakMovement = listOfNotNull(s.peakMovement, evidence.level.takeIf { usable }).maxByOrNull { it.ordinal },
                lastEvidenceAt = evidence.capturedAt
            )
        }
        pendingEvidence = active.id to summary
        val last = lastEvidenceFlushAt
        if (last == null || Duration.between(last, now) >= EVIDENCE_FLUSH_INTERVAL) flushEvidenceLocked(now)
    }

    /** Writes the unflushed evidence summary, if any. Must hold [mutex]. A failed write keeps it pending for the next attempt. */
    private suspend fun flushEvidenceLocked(now: Instant) {
        val (id, summary) = pendingEvidence ?: return
        val written = runCatching {
            repository.update { r -> r.copy(sessions = r.sessions.map { if (it.id == id) it.copy(evidence = summary) else it }) }
        }.isSuccess
        if (written) {
            pendingEvidence = null
            lastEvidenceFlushAt = now
        }
    }

    /** The session as observed, including evidence not yet written. Must hold [mutex]. */
    private fun withLiveEvidence(session: DrivingSession): DrivingSession {
        val (id, summary) = pendingEvidence ?: return session
        return if (session.id == id && session.state == DrivingSessionState.Active) session.copy(evidence = summary) else session
    }

    private fun clearPendingFor(id: DrivingSessionId) {
        if (pendingEvidence?.first == id) pendingEvidence = null
    }

    /** Counts one interaction fact against the active session, when the person allows it. Public for tests. */
    suspend fun recordInteraction(kind: InteractionKind) = mutex.withLock {
        val now = clock.instant()
        val record = current() ?: return@withLock
        if (!record.preferences.distractionAwareness) return@withLock
        val active = record.sessions.firstOrNull { it.state == DrivingSessionState.Active } ?: return@withLock
        val summary = active.interactions.let { i ->
            when (kind) {
                InteractionKind.AppOpened -> i.copy(appOpened = i.appOpened + 1, lastInteractionAt = now)
                InteractionKind.ScreenOn -> i.copy(screenOn = i.screenOn + 1, lastInteractionAt = now)
            }
        }
        runCatching { repository.update { r -> r.copy(sessions = r.sessions.map { if (it.id == active.id) it.copy(interactions = summary) else it }) } }
    }

    /** Must hold [mutex]. */
    private fun attachObserversLocked() {
        if (observing != null) return
        observing = scope.launch {
            launch {
                location.state.map { it.latest }.distinctUntilChanged().filter { it != null }.collect { recordSample(it!!) }
            }
            // The screen receiver exists only while the person allows phone-use awareness: switching it
            // off mid-session unregisters it; switching it back on registers it again (docs/adr/0026).
            launch {
                repository.record.map { it.preferences.distractionAwareness }.distinctUntilChanged()
                    .flatMapLatest { allowed -> if (allowed) interactions.interactions() else emptyFlow() }
                    .collect { recordInteraction(it) }
            }
            // The app coming to the front during a session is itself an interaction; the first
            // emission is the current state, not an event.
            launch { foreground.isForeground.drop(1).filter { it }.collect { recordInteraction(InteractionKind.AppOpened) } }
        }
    }

    /** Must hold [mutex]. */
    private fun detachObserversLocked() {
        observing?.cancel()
        observing = null
        windowMutable.value = emptyList()
    }

    private suspend fun reconcileLocked(now: Instant) {
        val record = current() ?: return
        val abandoned = record.sessions.map(::withLiveEvidence).filter { abandonPolicy.isAbandoned(it, now) }
        if (abandoned.isEmpty()) return
        val ids = abandoned.map { it.id }.toSet()
        val written = runCatching {
            repository.update { r ->
                r.copy(sessions = r.sessions.map { s ->
                    if (s.id in ids) withLiveEvidence(s).let { live -> live.copy(state = DrivingSessionState.Abandoned, endedAt = live.lastObservedAt.plus(abandonPolicy.idleAfter)) } else s
                })
            }
        }.isSuccess
        if (!written) return
        ids.forEach(::clearPendingFor)
        abandoned.forEach { repository.appendEvent(DrivingEvent.SessionEnded(it.subject, now, it.id, DrivingSessionState.Abandoned)) }
        detachObserversLocked()
    }

    private suspend fun activeSessionLocked(): DrivingSession? = current()?.sessions?.firstOrNull { it.state == DrivingSessionState.Active }

    /** The record, or null when the store cannot be trusted: nothing is read from a corrupt store. */
    private suspend fun current(): DrivingRecord? {
        val record = runCatching { repository.get() }.getOrNull() ?: return null
        return record.takeIf { repository.status.value == DrivingStoreStatus.Ready }
    }

    /** Null on success; the outcome to return on failure. */
    private suspend fun write(transform: (DrivingRecord) -> DrivingRecord): DrivingOutcome.Err? = try {
        repository.update(transform)
        null
    } catch (_: DrivingStorageException) {
        DrivingOutcome.Err(DrivingError.StorageUnavailable)
    }

    companion object {
        /** How much recent evidence the assessment may look back over. INITIAL DEFAULT. */
        private val WINDOW: Duration = Duration.ofMinutes(5)

        /** How often the evidence summary is written while fixes arrive. INITIAL DEFAULT. */
        val EVIDENCE_FLUSH_INTERVAL: Duration = Duration.ofSeconds(30)
    }
}

/** One read for one person. */
data class DrivingView(
    val sessions: List<DrivingSession>,
    val active: DrivingSession?,
    val assessment: DrivingAssessment,
    val share: DrivingShareGrant?,
    val preferences: DrivingPreferences,
    val now: Instant
)
