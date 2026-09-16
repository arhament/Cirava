package com.cirava.app.features.location

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.location.CollectionMode
import com.cirava.app.domain.location.LocationPresentationModel
import com.cirava.app.domain.location.LocationRepository
import com.cirava.app.domain.location.PermissionNeed
import com.cirava.app.domain.location.share.LocationSharingService
import com.cirava.app.domain.location.share.Viewer
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

/**
 * Drives the "Your location" surface, and the map's own-location marker through the
 * same [OwnLocationPresenter].
 *
 * Two intents are kept apart: what the person asked for ([wantsCollection], set only
 * by a tap) and whether a screen that shows their location is visible
 * ([visibleScreens]). Collection runs only when both hold, so leaving every such
 * screen stops the platform listener and coming back restarts it — and neither intent
 * survives process death, by design.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class LocationViewModel @Inject constructor(
    identity: IdentityRepository,
    private val repository: LocationRepository,
    private val presenter: OwnLocationPresenter,
    sharing: LocationSharingService
) : ViewModel(), LocationHost {

    private var wantsCollection = false
    private var visibleScreens = 0

    override val presentation: StateFlow<LocationPresentationModel> =
        presenter.presentation.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), presenter.current())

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
        visibleScreens += 1
        apply()
    }

    override fun screenStopped() {
        visibleScreens = (visibleScreens - 1).coerceAtLeast(0)
        apply()
    }

    override fun resumed() = repository.refreshSystemStatus()

    override fun onPermissionResult(result: PermissionResult) {
        val nothingGranted = !result.fineGranted && !result.coarseGranted
        presenter.permissionNeed.value =
            if (nothingGranted && !result.canAskAgain) PermissionNeed.DeniedPermanently else PermissionNeed.CanAsk
        repository.refreshSystemStatus()
    }

    private fun apply() {
        repository.setMode(if (wantsCollection && visibleScreens > 0) CollectionMode.ForegroundUse else CollectionMode.Idle)
    }
}
