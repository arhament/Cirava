package com.cirava.app.features.place

import com.cirava.app.core.text.res
import com.cirava.app.core.text.UiText
import com.cirava.app.R
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.place.Place
import com.cirava.app.domain.place.PlaceId
import com.cirava.app.domain.place.PlaceKind
import com.cirava.app.domain.place.PlaceOutcome
import com.cirava.app.domain.place.PlaceRepository
import com.cirava.app.domain.place.PlaceService
import com.cirava.app.domain.place.PlaceStoreStatus
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import com.cirava.app.domain.automation.AutomationGateway
import com.cirava.app.domain.automation.AutomationRule
import com.cirava.app.domain.automation.AutomationSync
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.CircleRepository
import com.cirava.app.features.automation.AutomationCopy
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Optional
import java.util.UUID
import javax.inject.Inject

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class PlacesViewModel @Inject constructor(
    private val identity: IdentityRepository,
    private val repository: PlaceRepository,
    private val service: PlaceService,
    /** Circles and rules for "tell my circle when I arrive" (5 Dec 2026). Absent in older tests: no switches. */
    private val circles: CircleRepository? = null,
    automations: Optional<AutomationGateway> = Optional.empty()
) : ViewModel(), PlacesHost {

    private val subject: StateFlow<AccountId?> = identity.sessionState
        .map { (it as? SessionState.Authenticated)?.session?.accountId }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val visible: StateFlow<List<Place>> = subject
        .flatMapLatest { account ->
            if (account == null) flowOf(emptyList())
            else repository.observePlacesFor(account).map { service.visibleTo(account, it) }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    override val list: StateFlow<PlacesListState> = combine(repository.status, visible) { status, places ->
        PlacesListState(status, places)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), PlacesListState(PlaceStoreStatus.Loading, emptyList()))

    private val selected = MutableStateFlow<PlaceId?>(null)
    override val detail: StateFlow<Place?> = combine(selected, visible) { id, places -> places.firstOrNull { it.id == id } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private val messageFlow = MutableStateFlow<PlaceMessage?>(null)
    override val message: StateFlow<PlaceMessage?> = messageFlow.asStateFlow()

    private val createdFlow = MutableStateFlow<PlaceId?>(null)
    override val created: StateFlow<PlaceId?> = createdFlow.asStateFlow()

    override fun select(id: PlaceId?) {
        selected.value = id
        if (id != null) reloadPlaceAlerts()
    }

    override fun clearMessage() {
        messageFlow.value = null
    }

    override fun consumeCreated() {
        createdFlow.value = null
    }

    override fun create(name: String, coordinate: Coordinate, kind: PlaceKind) = act(res(R.string.places_vm_saved)) { me ->
        service.create(me, name, coordinate, kind = kind).also { if (it is PlaceOutcome.Ok) createdFlow.value = it.value.id }
    }

    override fun rename(id: PlaceId, name: String) = act(res(R.string.places_vm_renamed)) { me -> service.rename(me, id, name) }
    override fun setKind(id: PlaceId, kind: PlaceKind) = act(res(R.string.places_vm_updated)) { me -> service.setKind(me, id, kind) }
    override fun delete(id: PlaceId) = act(res(R.string.places_vm_deleted)) { me ->
        service.delete(me, id).also { if (it is PlaceOutcome.Ok) forgetAlerts(me, id) }
    }

    override fun resetStore() {
        viewModelScope.launch {
            repository.reset()
            messageFlow.value = PlaceMessage.Success(res(R.string.places_vm_cleared))
        }
    }

    // ---- "tell my circle when I arrive / leave" (PlaceAlerts) ------------------------------------------

    private val automations: AutomationGateway? = automations.orElse(null)
    private val alertsFlow = MutableStateFlow<PlaceAlertsState>(
        if (this.automations == null || circles == null) PlaceAlertsState.Unavailable else PlaceAlertsState.Loading
    )
    override val alerts: StateFlow<PlaceAlertsState> = alertsFlow.asStateFlow()
    private val alertsLock = Mutex()
    private var rules: List<AutomationRule> = emptyList()

    private fun me(): AccountId? = (identity.sessionState.value as? SessionState.Authenticated)?.session?.accountId

    override fun reloadPlaceAlerts() {
        if (automations == null || circles == null) return
        viewModelScope.launch { alertsLock.withLock { readAlerts() } }
    }

    override fun setPlaceAlert(place: PlaceId, circle: CircleId, arrive: Boolean, on: Boolean, message: String) {
        val api = automations ?: return
        viewModelScope.launch {
            alertsLock.withLock {
                val me = me() ?: return@withLock
                (alertsFlow.value as? PlaceAlertsState.Content)?.let { alertsFlow.value = it.copy(busy = true) }
                val existing = PlaceAlerts.matching(rules, me, place.value, circle, arrive)
                val outcome: AutomationSync<*> = when {
                    // On: an existing rule (perhaps one the person turned off in the builder) is switched back
                    // on rather than duplicated; otherwise a new one is made.
                    on && existing.any { it.enabled } -> AutomationSync.Ok(Unit)
                    on && existing.isNotEmpty() -> api.setEnabled(existing.first().rule.id.value, true)
                    on -> api.create(UUID.randomUUID().toString(), PlaceAlerts.draft(me, place.value, circle, arrive, message))
                    // Off: every matching rule goes, so no forgotten copy keeps telling the circle.
                    else -> existing.map { api.delete(it.rule.id.value) }.firstOrNull { it !is AutomationSync.Ok } ?: AutomationSync.Ok(Unit)
                }
                messageFlow.value = when (outcome) {
                    is AutomationSync.Ok -> PlaceMessage.Success(
                        if (on) res(if (arrive) R.string.places_vm_alert_arrive_on else R.string.places_vm_alert_leave_on)
                        else res(R.string.places_vm_alert_off)
                    )
                    AutomationSync.Offline -> PlaceMessage.Failure(AutomationCopy.OFFLINE_NOT_SAVED)
                    AutomationSync.Unavailable -> PlaceMessage.Failure(AutomationCopy.UNAVAILABLE_DETAIL)
                    AutomationSync.SignedOut -> null
                    is AutomationSync.Refused -> PlaceMessage.Failure(AutomationCopy.refusal(outcome.reason))
                }
                readAlerts()
            }
        }
    }

    /** Reads the rules and turns them into switches. Only ever under [alertsLock]. */
    private suspend fun readAlerts() {
        val api = automations ?: return
        val repo = circles ?: return
        val me = me() ?: run { alertsFlow.value = PlaceAlertsState.Unavailable; return }
        val placeId = selected.value ?: return
        if (alertsFlow.value !is PlaceAlertsState.Content) alertsFlow.value = PlaceAlertsState.Loading
        val myCircles = runCatching { repo.observeCirclesFor(me).first() }.getOrDefault(emptyList())
        alertsFlow.value = when (val r = api.mine()) {
            is AutomationSync.Ok -> {
                rules = r.value
                PlaceAlertsState.Content(PlaceAlerts.rows(r.value, myCircles, me, placeId.value))
            }
            AutomationSync.Offline -> PlaceAlertsState.Failed(res(R.string.place_alerts_offline))
            AutomationSync.Unavailable, AutomationSync.SignedOut -> PlaceAlertsState.Unavailable
            is AutomationSync.Refused -> PlaceAlertsState.Failed(AutomationCopy.refusal(r.reason))
        }
    }

    /** A deleted place's rules would wait forever for a place nobody can reach; they go with it. */
    private fun forgetAlerts(me: AccountId, place: PlaceId) {
        val api = automations ?: return
        viewModelScope.launch {
            alertsLock.withLock {
                val mine = (api.mine() as? AutomationSync.Ok)?.value ?: return@withLock
                // Only the rules these switches make or recognise; a builder rule with conditions stays the
                // person's to remove, and the automations screen shows it.
                mine.filter { r ->
                    val circle = r.rule.circleId ?: return@filter false
                    listOf(true, false).any { arrive -> PlaceAlerts.matching(listOf(r), me, place.value, circle, arrive).isNotEmpty() }
                }.forEach { api.delete(it.rule.id.value) }
            }
        }
    }

    private fun act(successText: UiText, operation: suspend (AccountId) -> PlaceOutcome<*>) {
        viewModelScope.launch {
            val me = subject.value ?: return@launch
            messageFlow.value = when (val outcome = operation(me)) {
                is PlaceOutcome.Ok -> PlaceMessage.Success(successText)
                is PlaceOutcome.Err -> PlaceMessage.Failure(PlaceCopy.error(outcome.error))
            }
        }
    }
}
