package com.cirava.app.domain.location

import kotlinx.coroutines.flow.Flow

/**
 * Everything the platform tells a running collection. Failures are events, not
 * exceptions: the engine must be able to say *why* updates stopped.
 *
 * [Failure.cause] is a class name or short code — never a message that could carry a
 * coordinate.
 */
sealed interface LocationEvent {
    data class Sample(val sample: LocationSample) : LocationEvent
    data object ProviderUnavailable : LocationEvent
    data object ProviderRestored : LocationEvent
    data object PermissionLost : LocationEvent
    data class Failure(val cause: String) : LocationEvent
}

/**
 * The only boundary through which Android location APIs are reached. The domain and
 * everything above it depend on this interface; the platform implementation lives in
 * `data/location`.
 */
interface LocationDataSource {
    /** Reads the current grants and switches. Cheap; call it freely. */
    fun systemStatus(): LocationSystemStatus

    /** The platform's cached position, if any. Its age is whatever it is — never "now". */
    suspend fun lastKnown(): LocationSample?

    /**
     * Registers for updates under [plan] and emits until cancelled. Cancelling the
     * collector must unregister the platform listener; nothing may outlive the flow.
     */
    fun updates(plan: SamplingPlan): Flow<LocationEvent>
}
