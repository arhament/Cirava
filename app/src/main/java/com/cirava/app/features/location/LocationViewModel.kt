package com.cirava.app.features.location

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.location.CollectionMode
import com.cirava.app.domain.location.FreshnessPolicy
import com.cirava.app.domain.location.LocationPresentationModel
import com.cirava.app.domain.location.LocationRepository
import com.cirava.app.domain.location.LocationTruth
import com.cirava.app.domain.location.OwnLocationState
import com.cirava.app.domain.location.PermissionNeed
import com.cirava.app.domain.location.share.LocationSharingService
import com.cirava.app.domain.location.share.Viewer
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import java.time.Clock
import java.time.Instant
import javax.inject.Inject

/**
 * Drives the "Your location" surface.
 *
 * Two intents are kept apart: what the person asked for ([wantsCollection], set only
 * by a tap) and whether the screen is visible ([screenVisible]). Collection runs only
 * when both hold, so leaving the screen stops the platform listener and coming back
 * restarts it — and neither intent survives process death, by design.
 *
 * Freshness is re-derived every second from the injected clock so a position that
 * stops updating visibly ages without any new event.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class LocationViewModel @Inject constructor(
    identity: IdentityRepository,
    private val repository: LocationRepository,
    sharing: LocationSharingService,
    private val freshness: FreshnessPolicy,
    private val clock: Clock
) : ViewModel(), LocationHost {

    private val permissionNeed = MutableStateFlow(PermissionNeed.CanAsk)
    private var wantsCollection = false
    private var screenVisible = false

    private val ticker = flow {
        while (true) {
            emit(clock.instant())
            delay(TICK_MILLIS)
        }
    }

    override val presentation: StateFlow<LocationPresentationModel> =
        combine(repository.state, permissionNeed, ticker) { state, need, now -> present(state, need, now) }
            .stateIn(
                viewModelScope,
                SharingStarted.WhileSubscribed(5_000),
                present(repository.state.value, permissionNeed.value, clock.instant())
            )

    override val viewers: StateFlow<List<Viewer>> = identity.sessionState
        .map { (it as? SessionState.Authenticated)?.session?.accountId }
        .flatMapLatest { account -> if (account == null) flowOf(emptyList()) else sharing.whoCanSeeMe(account) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    override fun startCollecting() {
        wantsCollection = true
        apply()
    }

    override fun stopCollecting() {
        wantsCollection = false
        apply()
    }

    override fun screenStarted() {
        screenVisible = true
        apply()
    }

    override fun screenStopped() {
        screenVisible = false
        apply()
    }

    override fun resumed() = repository.refreshSystemStatus()

    override fun onPermissionResult(result: PermissionResult) {
        val nothingGranted = !result.fineGranted && !result.coarseGranted
        permissionNeed.value =
            if (nothingGranted && !result.canAskAgain) PermissionNeed.DeniedPermanently else PermissionNeed.CanAsk
        repository.refreshSystemStatus()
    }

    private fun apply() {
        repository.setMode(if (wantsCollection && screenVisible) CollectionMode.ForegroundUse else CollectionMode.Idle)
    }

    private fun present(state: OwnLocationState, need: PermissionNeed, now: Instant) =
        LocationCopy.present(LocationTruth.derive(state, now, freshness, need), now)

    private companion object {
        const val TICK_MILLIS = 1_000L
    }
}
