package com.cirava.app.domain.location

import kotlinx.coroutines.flow.StateFlow

/** What the engine is doing right now. Distinct from what the OS allows ([LocationSystemStatus]). */
sealed interface EnginePhase {
    /** No listener registered. */
    data object Idle : EnginePhase

    /** Listener registered, no fix received yet in this run. */
    data object Acquiring : EnginePhase

    /** Receiving fixes. */
    data object Running : EnginePhase

    /** Listener registered but the platform reports its provider disabled. */
    data object ProviderUnavailable : EnginePhase

    /** The platform reported an error and the listener was released. [cause] carries no coordinate. */
    data class Failed(val cause: String) : EnginePhase
}

/**
 * The engine's whole state for this device's own location. Everything the truth
 * model needs, nothing the UI should read directly.
 *
 * [latest] is either a fix from the current run or the platform's last-known
 * position; [latestIsLastKnown] says which, because the two must never be presented
 * the same way.
 */
data class OwnLocationState(
    val mode: CollectionMode,
    val system: LocationSystemStatus,
    val phase: EnginePhase,
    val latest: LocationSample?,
    val latestIsLastKnown: Boolean,
    val telemetry: LocationTelemetry.Snapshot
) {
    init {
        require(latest != null || !latestIsLastKnown) { "latestIsLastKnown requires a sample" }
    }
}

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
