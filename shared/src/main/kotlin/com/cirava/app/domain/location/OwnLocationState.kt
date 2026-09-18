package com.cirava.app.domain.location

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
