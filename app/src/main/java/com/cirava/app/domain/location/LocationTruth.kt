package com.cirava.app.domain.location

import java.time.Instant

/** Why permission is needed — decides the copy and whether another dialog is even possible. */
enum class PermissionNeed {
    /** Cirava has never asked on this device, or the person can be asked again. */
    CanAsk,

    /** Android will not show the dialog again; only App Settings can change it. */
    DeniedPermanently
}

/** Facts that qualify a truth without changing what it is. Always shown alongside, never instead. */
enum class LocationCaveat {
    BackgroundRestricted,
    PowerSaveMode,
    MockedLocation,
    ClockSkewSuspected
}

/**
 * What Cirava knows about this device's location — the single value a surface reads
 * to answer *what do we know, how old is it, how accurate is it, why isn't it
 * current, why can't we update it*.
 *
 * Deliberately not a boolean and not a flat enum: the states below need different
 * copy, different remediation and different visual weight, and a UI that collapses
 * them would be claiming more or less than the engine knows.
 */
sealed interface LocationTruth {
    val caveats: Set<LocationCaveat>

    /** Nothing can be collected until the person grants access. Nothing is collected meanwhile. */
    data class PermissionRequired(
        val need: PermissionNeed,
        override val caveats: Set<LocationCaveat>
    ) : LocationTruth

    /** The device's location switch is off. Not the person's permission decision. */
    data class ServicesDisabled(override val caveats: Set<LocationCaveat>) : LocationTruth

    /** Engine idle. A last-known position, if the platform has one, is carried with its age. */
    data class Idle(
        val lastKnown: LocationSample?,
        val lastKnownFreshness: LocationFreshness?,
        override val caveats: Set<LocationCaveat>
    ) : LocationTruth

    /** Listener registered, nothing received yet in this run. */
    data class Acquiring(
        val lastKnown: LocationSample?,
        val lastKnownFreshness: LocationFreshness?,
        override val caveats: Set<LocationCaveat>
    ) : LocationTruth

    /** A position exists. [isLastKnown] means it did not come from the current run. */
    data class Positioned(
        val sample: LocationSample,
        val freshness: LocationFreshness,
        val isLastKnown: Boolean,
        override val caveats: Set<LocationCaveat>
    ) : LocationTruth

    /** The platform says the provider is disabled while we are registered. */
    data class ProviderUnavailable(
        val lastKnown: LocationSample?,
        val lastKnownFreshness: LocationFreshness?,
        override val caveats: Set<LocationCaveat>
    ) : LocationTruth

    /** The platform reported an error. */
    data class Failed(
        val cause: String,
        val lastKnown: LocationSample?,
        val lastKnownFreshness: LocationFreshness?,
        override val caveats: Set<LocationCaveat>
    ) : LocationTruth

    companion object {

        /**
         * Pure derivation. Same engine state, same instant, same answer.
         *
         * Precedence is by what blocks what: no permission beats everything (nothing can
         * happen without it), then the services switch, then the engine phase. Freshness
         * is always computed from `capturedAt` against [now], never from `receivedAt`.
         */
        fun derive(
            state: OwnLocationState,
            now: Instant,
            policy: FreshnessPolicy,
            permissionNeed: PermissionNeed
        ): LocationTruth {
            val caveats = buildSet {
                if (state.system.backgroundRestricted) add(LocationCaveat.BackgroundRestricted)
                if (state.system.powerSaveMode) add(LocationCaveat.PowerSaveMode)
                state.latest?.let {
                    if (it.mocked) add(LocationCaveat.MockedLocation)
                    if (it.clockSkewSuspected) add(LocationCaveat.ClockSkewSuspected)
                }
            }
            if (state.system.permission == LocationPermissionStatus.NotGranted) {
                return PermissionRequired(permissionNeed, caveats)
            }
            if (!state.system.servicesEnabled) return ServicesDisabled(caveats)

            val lastKnown = state.latest?.takeIf { state.latestIsLastKnown }
            val lastKnownFreshness = lastKnown?.let { policy.classify(it.age(now)) }

            return when (val phase = state.phase) {
                EnginePhase.Idle -> Idle(lastKnown, lastKnownFreshness, caveats)
                EnginePhase.Acquiring -> Acquiring(lastKnown, lastKnownFreshness, caveats)
                EnginePhase.ProviderUnavailable -> ProviderUnavailable(lastKnown, lastKnownFreshness, caveats)
                is EnginePhase.Failed -> Failed(phase.cause, lastKnown, lastKnownFreshness, caveats)
                EnginePhase.Running -> {
                    val sample = state.latest
                    if (sample == null) Acquiring(null, null, caveats)
                    else Positioned(sample, policy.classify(sample.age(now)), state.latestIsLastKnown, caveats)
                }
            }
        }
    }
}
