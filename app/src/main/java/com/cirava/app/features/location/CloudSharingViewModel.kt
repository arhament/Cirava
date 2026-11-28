package com.cirava.app.features.location

import com.cirava.app.core.text.res
import com.cirava.app.core.text.UiText
import com.cirava.app.R
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cirava.app.data.identity.ApiResult
import com.cirava.app.data.identity.SessionAccess
import com.cirava.app.data.location.cloud.LocationCloudService
import com.cirava.app.data.location.cloud.LocationSharingSettings
import com.cirava.app.data.location.cloud.RealtimeState
import com.cirava.app.data.location.cloud.RemoteLocationApi
import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.CircleRepository
import com.cirava.app.domain.circle.MembershipState
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AccountOutcome
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.location.LocationPrecision
import com.cirava.app.domain.location.cloud.LocationPublicationState
import com.cirava.app.domain.location.share.LocationShareGrant
import com.cirava.contract.v1.CreateLocationGrantRequest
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
import java.time.Instant
import java.util.Optional
import javax.inject.Inject

/** Someone this person could share with: an active fellow member of an active circle. */
data class Shareable(val circleId: CircleId, val circleName: String, val account: AccountId)

/** A grant this person gave, as the server holds it, ready for the list. */
data class GivenShare(val grant: LocationShareGrant, val circleName: String?)

/** How this person is being seen (docs/adr/0038 §15–16): everything the sharing card shows, from server truth. */
data class CloudSharingUi(
    val available: Boolean,
    val decision: com.cirava.app.data.location.cloud.SharingDecision,
    val enabled: Boolean,
    val continuous: Boolean,
    val precision: LocationPrecision,
    val publication: LocationPublicationState,
    val given: List<GivenShare>,
    val receivedFrom: List<AccountId>,
    val shareable: List<Shareable>,
    val realtime: RealtimeState,
    val realtimeMode: String,
    val serverTime: Instant?,
    val busy: Boolean,
    val problem: UiText?,
    /** "Allow all the time" is held, so continuous sharing can restart by itself after a restart (docs/adr/0054). */
    val backgroundAllowed: Boolean = false
)

/** What the sharing card can ask for; a test stands in with a fixed state. */
interface CloudSharingHost {
    val ui: StateFlow<CloudSharingUi>
    fun setEnabled(enabled: Boolean)
    fun setContinuous(continuous: Boolean)
    /** The opt-in after the disclosure (docs/adr/0054): sharing on, kept on when the app is closed. */
    fun turnOnContinuous()
    /** "Not now": Cirava stays usable and nothing is shared; the person can turn sharing on later. */
    fun decline()
    /** Re-read what Android allows (after the person returns from a permission screen). */
    fun permissionsChanged() {}
    fun setPrecision(precision: LocationPrecision)
    fun share(target: Shareable, validForSeconds: Long?)
    fun revoke(grantId: String)
    fun stopSharing()
    fun refresh()
}

/** Durations the sharing sheet offers (docs/adr/0038 §14): few, and the server's clock decides when they end. */
enum class ShareDuration(@androidx.annotation.StringRes val label: Int, val seconds: Long?) {
    FifteenMinutes(R.string.cloud_sharing_vm_fifteen_minutes, 15 * 60),
    OneHour(R.string.cloud_sharing_vm_one_hour, 60 * 60),
    UntilStopped(R.string.cloud_sharing_vm_until_i_stop, null)
}

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class CloudSharingViewModel @Inject constructor(
    identity: IdentityRepository,
    private val session: SessionAccess,
    api: Optional<RemoteLocationApi>,
    private val cloud: LocationCloudService,
    private val settings: LocationSharingSettings,
    circles: CircleRepository,
    private val continuousController: com.cirava.app.data.location.cloud.ContinuousSharingController
) : ViewModel(), CloudSharingHost {
    private val backgroundAllowed = MutableStateFlow(continuousController.canStartInBackground())
    private val api: RemoteLocationApi? = api.orElse(null)
    private val busy = MutableStateFlow(false)
    private val problem = MutableStateFlow<UiText?>(null)

    private val account = identity.sessionState.map { (it as? SessionState.Authenticated)?.session?.accountId }

    private val shareable = account.flatMapLatest { me ->
        if (me == null) flowOf(emptyList()) else circles.observeCirclesFor(me).flatMapLatest { list ->
            if (list.isEmpty()) flowOf(emptyList()) else combine(list.map { c -> circles.observeMemberships(c.id).map { ms -> c to ms } }) { pairs ->
                pairs.flatMap { (c, ms) -> ms.filter { it.state == MembershipState.Active && it.accountId != me }.map { Shareable(c.id, c.displayName, it.accountId) } }
            }
        }
    }

    private val circleNames = account.flatMapLatest { me -> if (me == null) flowOf(emptyMap()) else circles.observeCirclesFor(me).map { it.associate { c -> c.id to c.displayName } } }

    override val ui: StateFlow<CloudSharingUi> = combine(
        combine(settings.settings, cloud.publicationState, cloud.givenGrants) { s, p, g -> Triple(s, p, g) },
        combine(shareable, circleNames, cloud.realtime) { sh, names, rt -> Triple(sh, names, rt) },
        busy, problem, backgroundAllowed
    ) { (s, p, g), (sh, names, rt), b, pr, bg ->
        val givenNow = g?.given.orEmpty()
        CloudSharingUi(
            available = this.api != null,
            decision = s.decision,
            enabled = s.enabled, continuous = s.continuous, precision = s.precision, publication = p,
            given = givenNow.map { GivenShare(it, names[it.circleId]) },
            receivedFrom = g?.received.orEmpty().map { it.granter }.distinct(),
            shareable = sh.filter { cand -> givenNow.none { it.circleId == cand.circleId && it.recipient == cand.account } },
            realtime = rt, realtimeMode = cloud.mode, serverTime = g?.fetchedAt, busy = b, problem = pr, backgroundAllowed = bg
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), CloudSharingUi(api.isPresent, com.cirava.app.data.location.cloud.SharingDecision.NotConfigured, false, false, LocationPrecision.Precise, LocationPublicationState.NotSharing, emptyList(), emptyList(), emptyList(), RealtimeState.Disconnected, cloud.mode, null, false, null))

    override fun setEnabled(enabled: Boolean) {
        if (!enabled) { stopSharing(); return }
        settings.update { it.copy(decision = com.cirava.app.data.location.cloud.SharingDecision.Enabled) }
    }

    override fun setContinuous(continuous: Boolean) = settings.update {
        if (continuous) it.copy(continuous = true, decision = com.cirava.app.data.location.cloud.SharingDecision.Enabled) else it.copy(continuous = false)
    }

    override fun turnOnContinuous() = setContinuous(true)

    override fun decline() = settings.update { it.copy(decision = com.cirava.app.data.location.cloud.SharingDecision.Paused) }

    override fun permissionsChanged() { backgroundAllowed.value = continuousController.canStartInBackground() }

    override fun setPrecision(precision: LocationPrecision) = settings.update { it.copy(precision = precision) }

    override fun share(target: Shareable, validForSeconds: Long?) {
        val api = api ?: return
        viewModelScope.launch {
            busy.value = true
            when (val r = session.withAccess { api.grant(it, target.circleId.value, CreateLocationGrantRequest(target.account.value, validForSeconds)) }) {
                is AccountOutcome.Ok -> { problem.value = null; settings.update { it.copy(decision = com.cirava.app.data.location.cloud.SharingDecision.Enabled) }; cloud.refreshVisibility() }
                AccountOutcome.Offline -> problem.value = res(R.string.cloud_sharing_vm_offline_nothing_shared)
                AccountOutcome.SignedOut -> problem.value = res(R.string.cloud_sharing_vm_session_ended_sign_in)
                is AccountOutcome.Failed -> problem.value = res(R.string.cloud_sharing_vm_refused, r.message)
            }
            busy.value = false
        }
    }

    override fun revoke(grantId: String) {
        val api = api ?: return
        viewModelScope.launch {
            busy.value = true
            when (val r = session.withAccess { api.revoke(it, grantId) }) {
                is AccountOutcome.Ok -> { problem.value = null; cloud.refreshVisibility() }
                AccountOutcome.Offline -> problem.value = res(R.string.cloud_sharing_vm_offline_still_sharing)
                AccountOutcome.SignedOut -> problem.value = res(R.string.cloud_sharing_vm_session_ended)
                is AccountOutcome.Failed -> problem.value = res(R.string.cloud_sharing_vm_refused, r.message)
            }
            busy.value = false
        }
    }

    override fun stopSharing() { viewModelScope.launch { cloud.stopSharing() } }

    override fun refresh() { viewModelScope.launch { cloud.refreshVisibility() } }
}
