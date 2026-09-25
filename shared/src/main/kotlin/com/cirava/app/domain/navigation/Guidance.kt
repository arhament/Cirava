package com.cirava.app.domain.navigation

import java.time.Duration
import java.time.Instant

/**
 * Whether this device can guide at all, and — when it cannot — the one fact the person
 * is entitled to. Every value here corresponds to a real refusal the navigation provider
 * can give; none of them is a placeholder, and none of them is guessed (docs/adr/0043).
 */
enum class GuidanceAvailability {
    /** Guidance can start. */
    Ready,

    /** The provider's terms have not been accepted on this device yet; the person must be asked. */
    TermsNotAccepted,

    /** This build has no navigation key. */
    NotConfigured,

    /** The project is not entitled to navigation. Nothing the person can fix. */
    NotAuthorized,

    /** Location permission is missing, so nothing can be guided. */
    LocationPermissionMissing,

    /** The provider could not be reached to set up guidance. */
    NetworkError
}

/** Where active guidance is. Separate from [TripState]: a trip can be Active with guidance merely Idle. */
enum class GuidanceState {
    /** Not guiding. */
    Idle,

    /** A destination has been handed over and a route is being computed by the navigator. */
    Preparing,

    /** Turn-by-turn guidance is running. */
    Guiding,

    /** The navigator reported arrival at the final destination. */
    Arrived,

    /** Guidance was stopped by the person or by the trip ending. */
    Stopped,

    /** The navigator refused or failed; [GuidanceFailure] says which. */
    Failed
}

/** Why guidance could not be started or continued. Mapped from the provider's own route status. */
enum class GuidanceFailure {
    NoRouteFound,
    NetworkError,
    LocationUnknown,
    LocationDisabled,
    QuotaExceeded,
    DestinationRejected,
    Cancelled,
    Unknown
}

/**
 * What the navigator says about the rest of the journey while it is guiding. This is a
 * *live* figure from the guidance engine — the only ETA source in Cirava that includes
 * traffic — so it feeds [Eta.fromProvider] rather than being recomputed from the route
 * (docs/adr/0043). Asking the navigator costs nothing; asking the Routes API again would.
 */
data class GuidanceProgress(
    val remaining: Duration,
    val metresRemaining: Int,
    /** The navigator's own delay reading, where it has one. Shown as words, never as a number. */
    val delay: TrafficDelay = TrafficDelay.Unknown,
    val reportedAt: Instant
) {
    init {
        require(!remaining.isNegative) { "remaining time cannot be negative" }
        require(metresRemaining >= 0) { "remaining distance cannot be negative" }
    }

    fun toEta(now: Instant): EtaSnapshot = Eta.fromProvider(remaining, now)

    override fun toString(): String = "GuidanceProgress(remaining=$remaining, metres=$metresRemaining, delay=$delay)"
}

enum class TrafficDelay {
    Unknown,
    Light,
    Medium,
    Heavy;

    /** The words a person reads. Nothing here implies a number Cirava cannot stand behind. */
    val label: String
        get() = when (this) {
            Unknown -> ""
            Light -> "Traffic is light"
            Medium -> "Some traffic"
            Heavy -> "Heavy traffic"
        }
}

/**
 * Everything a navigation surface needs to know, in Cirava's own words. Built by the
 * boundary from the provider's callbacks; no screen ever holds a navigator.
 */
data class GuidanceStatus(
    val availability: GuidanceAvailability,
    val state: GuidanceState = GuidanceState.Idle,
    val progress: GuidanceProgress? = null,
    val failure: GuidanceFailure? = null
) {
    val isGuiding: Boolean get() = state == GuidanceState.Guiding || state == GuidanceState.Preparing

    /** True when the person can be offered a "Start navigation" action honestly. */
    val canStart: Boolean get() = availability == GuidanceAvailability.Ready && !isGuiding
}
