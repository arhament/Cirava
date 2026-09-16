package com.cirava.app.features.location

import com.cirava.app.domain.location.FreshnessPolicy
import com.cirava.app.domain.location.LocationPresentationModel
import com.cirava.app.domain.location.LocationRepository
import com.cirava.app.domain.location.LocationTruth
import com.cirava.app.domain.location.PermissionNeed
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import java.time.Clock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The one derivation of "what Cirava knows about this device's location" as words and
 * numbers, shared by every surface that shows it (the location screen, the map).
 * Re-derived every second from the injected clock so a position that stops updating
 * visibly ages, on every surface at once.
 *
 * [permissionNeed] is process-wide because the platform dialog is: once Android will
 * no longer show it, every surface must stop offering it.
 */
@Singleton
class OwnLocationPresenter @Inject constructor(
    private val repository: LocationRepository,
    private val freshness: FreshnessPolicy,
    private val clock: Clock
) {
    val permissionNeed = MutableStateFlow(PermissionNeed.CanAsk)

    private val ticker = flow {
        while (true) {
            emit(clock.instant())
            delay(TICK_MILLIS)
        }
    }

    val presentation: Flow<LocationPresentationModel> =
        combine(repository.state, permissionNeed, ticker) { state, need, now ->
            LocationCopy.present(LocationTruth.derive(state, now, freshness, need), now)
        }

    /** A synchronous snapshot for initial state, without waiting for the first tick. */
    fun current(): LocationPresentationModel {
        val now = clock.instant()
        return LocationCopy.present(LocationTruth.derive(repository.state.value, now, freshness, permissionNeed.value), now)
    }

    private companion object {
        const val TICK_MILLIS = 1_000L
    }
}
