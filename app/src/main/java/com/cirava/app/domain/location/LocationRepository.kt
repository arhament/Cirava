package com.cirava.app.domain.location

import kotlinx.coroutines.flow.StateFlow

/**
 * The domain's handle on this device's own location. There is exactly one engine
 * per process; screens set a [CollectionMode] and observe [state].
 *
 * Nothing here reads another person's location: that goes through the sharing
 * grant and the permission evaluator, and will require a backend.
 */
interface LocationRepository {
    val state: StateFlow<OwnLocationState>

    /** Idempotent. Switching to [CollectionMode.Idle] releases the platform listener. */
    fun setMode(mode: CollectionMode)

    /** Re-reads grants and switches. Call on every resume; they change behind the app's back. */
    fun refreshSystemStatus()
}
