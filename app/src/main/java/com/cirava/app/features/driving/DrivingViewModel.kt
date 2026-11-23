package com.cirava.app.features.driving

import com.cirava.app.core.text.res
import com.cirava.app.core.text.UiText
import com.cirava.app.R
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.CircleLifecyclePolicy
import com.cirava.app.domain.circle.CircleRepository
import com.cirava.app.domain.circle.MembershipState
import com.cirava.app.domain.driving.DrivingGrantPolicy
import com.cirava.app.domain.driving.DrivingOutcome
import com.cirava.app.domain.driving.DrivingPreferences
import com.cirava.app.domain.driving.DrivingRepository
import com.cirava.app.domain.driving.DrivingSessionId
import com.cirava.app.domain.driving.DrivingSessionState
import com.cirava.app.domain.driving.DrivingStoreStatus
import com.cirava.app.domain.driving.service.DrivingService
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.safety.service.SafetyService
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
import java.time.Instant
import javax.inject.Inject

/**
 * Drives the driving screens from one re-evaluated read. Location collection is not
 * asked for here: the driving screen itself is a location-visible screen and talks to
 * the existing `LocationHost` (like the map does), so evidence flows through the Phase 5
 * engine and stops when the screen goes; nothing is collected in the background
 * (docs/adr/0024). A one-second ticker keeps the elapsed time honest while visible.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class DrivingViewModel @Inject constructor(
    identity: IdentityRepository,
    private val repository: DrivingRepository,
    private val service: DrivingService,
    private val circles: CircleRepository,
    private val safety: SafetyService,
    private val clock: Clock
) : ViewModel(), DrivingHost {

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

    private val myCircles: StateFlow<List<Circle>> = subject
        .flatMapLatest { me ->
            if (me == null) flowOf(emptyList())
            else circles.observeCirclesFor(me).mapLatest { list ->
                val now = clock.instant()
                list.filter { CircleLifecyclePolicy.isActive(it, now) && circles.getMembership(it.id, me)?.state == MembershipState.Active }
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    override val overview: StateFlow<DrivingOverviewState> =
        combine(subject, repository.status, repository.record, service.window, ticker) { me, status, _, _, _ -> me to status }
            .mapLatest { (me, status) ->
                when {
                    me == null -> DrivingOverviewState.NoSession
                    status == DrivingStoreStatus.Loading -> DrivingOverviewState.Loading
                    status != DrivingStoreStatus.Ready -> DrivingOverviewState.Unavailable(status)
                    else -> {
                        val view = service.visibleTo(me)
                        val safetyView = safety.visibleTo(me)
                        DrivingOverviewState.Content(
                            active = view.active,
                            assessment = view.assessment,
                            safety = safetyView.activeSession,
                            recent = view.sessions.filter { it.state != DrivingSessionState.Active }.take(RECENT_LIMIT),
                            share = view.share,
                            shareCircleName = view.share?.let { circles.getCircle(it.circleId)?.displayName },
                            preferences = view.preferences,
                            now = view.now,
                            reachesOtherPhones = service.reachesOtherPhones
                        )
                    }
                }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), DrivingOverviewState.Loading)

    override val settings: StateFlow<DrivingSettingsState> =
        combine(subject, repository.record, myCircles) { me, record, mine ->
            val now = clock.instant()
            DrivingSettingsState(
                preferences = record.preferences,
                share = me?.let { account -> record.grants.firstOrNull { it.granter == account && DrivingGrantPolicy.isEffective(it, now) } },
                circles = mine,
                reachesOtherPhones = service.reachesOtherPhones
            )
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), DrivingSettingsState(DrivingPreferences.Default, null, emptyList()))

    private val messageFlow = MutableStateFlow<DrivingMessage?>(null)
    override val message: StateFlow<DrivingMessage?> = messageFlow.asStateFlow()

    override fun now(): Instant = clock.instant()

    override fun screenStarted() {
        visibleScreens.value += 1
        // Whatever an earlier attempt could not deliver (no signal, server down) is offered again.
        subject.value?.let { me -> viewModelScope.launch { service.publishPresence(me) } }
    }
    override fun screenStopped() { visibleScreens.value = (visibleScreens.value - 1).coerceAtLeast(0) }

    override fun startDriving() = act { me ->
        service.startSession(me).reportTold(me) { res(R.string.driving_vm_started) }
    }

    override fun endDriving(id: DrivingSessionId) = act { me ->
        service.endSession(me, id).reportTold(me) { s -> res(R.string.driving_vm_ended_after, DrivingCopy.duration(s.elapsedAt(clock.instant()))) }
    }

    override fun shareWith(circleId: CircleId?) = act { me ->
        if (circleId == null) service.stopSharing(me).reportTold(me) { res(R.string.driving_vm_private) }
        else service.share(me, circleId).reportTold(me) { res(R.string.driving_vm_shared) }
    }

    override fun setDistractionAwareness(enabled: Boolean) = act { me ->
        service.setPreferences(me) { it.copy(distractionAwareness = enabled) }.report { null }
    }

    override fun resetStore() {
        viewModelScope.launch {
            repository.reset()
            messageFlow.value = DrivingMessage.Success(res(R.string.driving_vm_records_cleared))
        }
    }

    override fun clearMessage() { messageFlow.value = null }

    private fun act(block: suspend (AccountId) -> Unit) {
        val me = subject.value ?: run { messageFlow.value = DrivingMessage.Failure(res(R.string.driving_vm_sign_in_first)); return }
        viewModelScope.launch { block(me) }
    }

    /**
     * Reports an act that other phones should learn about, after telling the server. The sentence
     * says what actually happened: a circle that could not be told is not told it was.
     */
    private suspend fun <T> DrivingOutcome<T>.reportTold(me: AccountId, success: (T) -> UiText) {
        if (this !is DrivingOutcome.Ok) return report(success)
        val told = service.publishPresence(me)
        val shared = service.effectiveShare(me) != null
        val note = when {
            !shared -> null
            told == null -> DrivingCopy.REMOTE_LIMITATION
            !told -> DrivingCopy.NOT_YET_TOLD
            else -> null
        }
        messageFlow.value = DrivingMessage.Success(note?.let { res(R.string.driving_vm_sentence_then_note, success(value), it) } ?: success(value))
    }

    private fun <T> DrivingOutcome<T>.report(success: (T) -> UiText?) {
        when (this) {
            is DrivingOutcome.Ok -> success(value)?.let { messageFlow.value = DrivingMessage.Success(it) }
            is DrivingOutcome.Err -> messageFlow.value = DrivingMessage.Failure(DrivingCopy.error(error))
        }
    }

    private companion object {
        const val TICK_MILLIS = 1_000L
        const val RECENT_LIMIT = 5
    }
}
