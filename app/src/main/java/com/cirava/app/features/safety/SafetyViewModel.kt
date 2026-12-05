package com.cirava.app.features.safety

import com.cirava.app.core.text.raw
import com.cirava.app.core.text.res
import com.cirava.app.core.text.UiText
import com.cirava.app.R
import com.cirava.app.data.location.cloud.EmergencyLocationShare
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.CircleLifecyclePolicy
import com.cirava.app.domain.circle.CircleRepository
import com.cirava.app.domain.circle.MembershipState
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.safety.SafetyAlert
import com.cirava.app.domain.safety.SafetyAlertCause
import com.cirava.app.domain.safety.SafetyAlertId
import com.cirava.app.domain.safety.SafetyAlertResolution
import com.cirava.app.domain.safety.SafetyOutcome
import com.cirava.app.domain.safety.SafetyPreferencesStore
import com.cirava.app.domain.safety.SafetyRepository
import com.cirava.app.domain.safety.SafetySessionId
import com.cirava.app.domain.safety.SafetySessionKind
import com.cirava.app.domain.safety.SafetySessionState
import com.cirava.app.domain.safety.SafetyStoreStatus
import com.cirava.app.domain.safety.service.SafetyService
import com.cirava.app.domain.place.PlaceId
import com.cirava.app.domain.place.PlaceRepository
import com.cirava.app.domain.safety.SafetyWatch
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.Clock
import java.time.Duration
import java.time.Instant
import javax.inject.Inject

/**
 * Drives every safety screen from one re-authorized read: whenever the store, the
 * circles, the session or the clock tick changes, [SafetyService.visibleTo] is asked
 * again — which also evaluates deadlines, so a miss is recorded within a tick of its
 * time while a safety screen is open, and on the next read otherwise (docs/adr/0020).
 * The ticker runs only while a safety screen is visible.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class SafetyViewModel @Inject constructor(
    identity: IdentityRepository,
    private val repository: SafetyRepository,
    private val circles: CircleRepository,
    private val service: SafetyService,
    private val preferences: SafetyPreferencesStore,
    private val clock: Clock,
    private val places: PlaceRepository,
    /** "Let them see where I am" on the help dialog (5 Dec 2026). Null in tests that predate it. */
    private val emergencyShare: com.cirava.app.data.location.cloud.EmergencyLocationShare? = null,
    /** "I'm here" into the circle chat (5 Dec 2026). Null in tests that predate it. */
    private val imHere: com.cirava.app.data.safety.ImHereCheckIn? = null
) : ViewModel(), SafetyHost {

    /**
     * Whether the server can actually carry an alert (docs/adr/0045).
     *
     * Asked of the service, which holds the gateway, so the screens state a capability rather than
     * assume one. It was a constant sentence saying Cirava could not reach anybody - true until this
     * phase bound a gateway, and a lie afterwards.
     */
    override val remoteDeliveryAvailable: Boolean get() = service.remoteDeliveryAvailable

    private val subject: StateFlow<AccountId?> = identity.sessionState
        .map { (it as? SessionState.Authenticated)?.session?.accountId }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val visibleScreens = MutableStateFlow(0)
    private val ticker = visibleScreens.flatMapLatest { count ->
        if (count <= 0) flowOf(clock.instant())
        else flow {
            while (true) {
                emit(clock.instant())
                delay(TICK_MILLIS)
            }
        }
    }

    // Observes each circle's memberships, not just my circle list: someone joining or leaving
    // changes who would be waited on, and the count must follow.
    private val audiences: StateFlow<List<AudienceOption>> = subject
        .flatMapLatest { me ->
            if (me == null) flowOf(emptyList())
            else circles.observeCirclesFor(me).flatMapLatest { list ->
                val now = clock.instant()
                val active = list.filter { CircleLifecyclePolicy.isActive(it, now) }
                if (active.isEmpty()) flowOf(emptyList())
                else combine(active.map { circle -> circles.observeMemberships(circle.id).map { circle to it } }) { pairs ->
                    pairs.mapNotNull { (circle, memberships) ->
                        val mine = memberships.firstOrNull { it.accountId == me }
                        if (mine?.state != MembershipState.Active) null
                        else AudienceOption(circle, memberships.count { it.state == MembershipState.Active && it.accountId != me })
                    }
                }
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    override val overview: StateFlow<SafetyOverviewState> =
        combine(subject, repository.status, repository.observeSessions(), repository.observeAlerts(), audiences, ticker) { values ->
            @Suppress("UNCHECKED_CAST")
            Inputs(values[0] as AccountId?, values[1] as SafetyStoreStatus, values[4] as List<AudienceOption>)
        }
            .mapLatest { (me, status, options) ->
                when {
                    me == null -> SafetyOverviewState.NoSession
                    status == SafetyStoreStatus.Loading -> SafetyOverviewState.Loading
                    status != SafetyStoreStatus.Ready -> SafetyOverviewState.Unavailable(status)
                    else -> content(me, options)
                }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SafetyOverviewState.Loading)

    private data class Inputs(val me: AccountId?, val status: SafetyStoreStatus, val audiences: List<AudienceOption>)

    private suspend fun content(me: AccountId, options: List<AudienceOption>): SafetyOverviewState.Content {
        val view = service.visibleTo(me)
        val names = mutableMapOf<CircleId, UiText>()
        suspend fun name(id: CircleId): UiText = names.getOrPut(id) { circles.getCircle(id)?.displayName?.raw() ?: res(R.string.safety_vm_a_circle) }
        suspend fun row(alert: SafetyAlert) = AlertRow(alert, name(alert.audience), alert.subject == me, alert.acknowledgedBy(me))
        val active = view.activeSession
        return SafetyOverviewState.Content(
            activeSession = active,
            activeCircleName = active?.let { name(it.audience) },
            myOpenAlerts = view.openAlerts.filter { it.subject == me }.map { row(it) },
            audienceOpenAlerts = view.openAlerts.filter { it.subject != me }.map { row(it) },
            recentSessions = view.sessions.filter { it.state != SafetySessionState.Active }.take(RECENT_LIMIT),
            recentAlerts = view.alerts.filter { it.state.isTerminal }.take(RECENT_LIMIT).map { row(it) },
            audiences = options,
            now = view.now
        )
    }

    private val selected = MutableStateFlow<SafetyAlertId?>(null)
    override val alertDetail: StateFlow<SafetyAlertDetailState> =
        combine(subject, selected, repository.observeAlerts(), repository.observeSessions(), ticker) { me, id, _, _, now -> Triple(me, id, now) }
            .mapLatest { (me, id, now) ->
                if (me == null || id == null) return@mapLatest SafetyAlertDetailState.Unavailable
                val alert = service.alertVisibleTo(me, id) ?: return@mapLatest SafetyAlertDetailState.Unavailable
                val session = (alert.cause as? SafetyAlertCause.MissedCheckIn)?.let { repository.getSession(it.sessionId) }
                SafetyAlertDetailState.Content(
                    row = AlertRow(alert, circles.getCircle(alert.audience)?.displayName?.raw() ?: res(R.string.safety_vm_a_circle), alert.subject == me, alert.acknowledgedBy(me)),
                    session = session,
                    now = now
                )
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SafetyAlertDetailState.Loading)

    private val arrivalPlaces = subject
        .flatMapLatest { me -> if (me == null) flowOf(emptyList()) else places.observePlacesFor(me) }
        .map { list -> list.map { ArrivalPlace(it.id, it.name) } }

    override val settings: StateFlow<SafetySettingsState> =
        combine(preferences.preferences, audiences, arrivalPlaces) { p, options, saved -> SafetySettingsState(p, options, saved) }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SafetySettingsState(preferences.preferences.value, emptyList()))

    private val messageFlow = MutableStateFlow<SafetyMessage?>(null)
    override val message: StateFlow<SafetyMessage?> = messageFlow.asStateFlow()

    override fun now(): Instant = clock.instant()

    override fun screenStarted() { visibleScreens.value += 1 }
    override fun screenStopped() { visibleScreens.value = (visibleScreens.value - 1).coerceAtLeast(0) }

    override fun start(audience: CircleId, kind: SafetySessionKind, note: String?, duration: Duration, arriveAt: PlaceId?) = act {
        val watching = arriveAt?.let { SafetyWatch.ArrivingAtPlace(it.value) }
        service.start(it, audience, kind, note, duration, watching).report {
            if (watching != null) res(R.string.safety_vm_check_in_started_watching)
            else res(R.string.safety_vm_check_in_started)
        }
    }

    override fun completeSession(id: SafetySessionId) = act { service.complete(it, id).report { res(R.string.safety_vm_check_in_complete) } }

    override fun cancelSession(id: SafetySessionId) = act { service.cancel(it, id).report { res(R.string.safety_vm_check_in_cancelled) } }

    override val canShareLocationOnHelp: Boolean get() = emergencyShare?.available == true

    override fun requestHelp(audience: CircleId, shareLocation: Boolean) = act { me ->
        // The alert first and on its own: nothing about locations may delay asking for help.
        val outcome = service.requestHelp(me, audience)
        // The copy reads what the server actually answered per person, rather than asserting it.
        outcome.report { alert -> SafetyCopy.helpRecorded(alert) }
        val share = emergencyShare
        if (shareLocation && share != null && outcome is SafetyOutcome.Ok) {
            val shared = runCatching { share.shareWith(me, audience) }.getOrElse { EmergencyLocationShare.Outcome(0, 1) }
            val current = (messageFlow.value as? SafetyMessage.Success)?.text ?: return@act
            messageFlow.value = SafetyMessage.Success(res(R.string.safety_vm_help_and_location, current, SafetyCopy.helpLocation(shared)))
        }
    }

    override val canSayImHere: Boolean get() = imHere != null

    override fun sayImHere(audience: CircleId) = act { me ->
        val post = imHere ?: return@act
        val circleName = circles.getCircle(audience)?.displayName
        messageFlow.value = when (val r = runCatching { post.post(me, audience) }.getOrElse { com.cirava.app.data.safety.ImHereCheckIn.Outcome.Failed }) {
            is com.cirava.app.data.safety.ImHereCheckIn.Outcome.Posted ->
                SafetyMessage.Success(if (circleName != null) res(R.string.safety_vm_im_here_sent, circleName, r.text) else res(R.string.safety_vm_im_here_sent_no_name, r.text))
            com.cirava.app.data.safety.ImHereCheckIn.Outcome.Failed -> SafetyMessage.Failure(res(R.string.safety_vm_im_here_failed))
        }
    }

    override fun selectAlert(id: SafetyAlertId) { selected.value = id }

    override fun acknowledge(id: SafetyAlertId) = act { service.acknowledge(it, id).report { res(R.string.safety_vm_acknowledged) } }

    override fun resolve(id: SafetyAlertId, resolution: SafetyAlertResolution) = act {
        service.resolve(it, id, resolution).report {
            when (resolution) {
                SafetyAlertResolution.ConfirmedOkay -> res(R.string.safety_vm_alert_resolved)
                SafetyAlertResolution.Withdrawn -> res(R.string.safety_vm_alert_withdrawn)
            }
        }
    }

    override fun setDefaultAudience(id: CircleId?) = preferences.update { it.copy(defaultAudience = id) }
    override fun setDefaultDuration(duration: Duration) = preferences.update { it.copy(defaultDuration = duration) }

    override fun resetStore() {
        viewModelScope.launch {
            repository.reset()
            messageFlow.value = SafetyMessage.Success(res(R.string.safety_vm_records_cleared))
        }
    }

    override fun clearMessage() { messageFlow.value = null }

    private fun act(block: suspend (AccountId) -> Unit) {
        val me = subject.value ?: run { messageFlow.value = SafetyMessage.Failure(res(R.string.safety_vm_sign_in_first)); return }
        viewModelScope.launch { block(me) }
    }

    private fun <T> SafetyOutcome<T>.report(success: (T) -> UiText) {
        messageFlow.value = when (this) {
            // Done here, and said so; but if the server has not heard, the circle may not know yet,
            // and that is the part of the sentence a person needs most.
            is SafetyOutcome.Ok -> SafetyMessage.Success(
                success(value).let { if (service.unsentToServer.value) SafetyCopy.withNotYetSent(it) else it }
            )
            is SafetyOutcome.Err -> SafetyMessage.Failure(SafetyCopy.error(error))
        }
    }

    private companion object {
        const val TICK_MILLIS = 1_000L
        const val RECENT_LIMIT = 5
    }
}
