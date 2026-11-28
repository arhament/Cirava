package com.cirava.app.domain.location.cloud

import java.time.Instant

/**
 * Whether this device is publishing its person's location to Cirava, and why not
 * when it is not (docs/adr/0038 §10). Publishing never starts by itself: it needs a
 * signed-in session, at least one effective grant given by this person, the person's
 * own switch, and a provider that can deliver — and it stops the moment any of them
 * goes.
 */
sealed interface LocationPublicationState {
    /** Nobody is signed in, or this build has no location service. */
    data object NotSharing : LocationPublicationState

    /** Signed in, and this person has never decided about sharing on this phone (docs/adr/0054). Nothing is sent. */
    data object NotChosen : LocationPublicationState

    /** The person paused sharing, or declined it. Nothing is sent, and nothing restarts it but the person (docs/adr/0054). */
    data object PausedByYou : LocationPublicationState

    /** Sharing is on; waiting for the first fix that is worth sending. */
    data object Preparing : LocationPublicationState

    /** Publishing. [lastPublishedAt] is the capture time of the last accepted point. */
    data class Sharing(val lastPublishedAt: Instant?, val mode: PublishingMode) : LocationPublicationState

    /** Sharing is on but this device is holding back, and says why. */
    data class Paused(val reason: PauseReason, val lastPublishedAt: Instant?) : LocationPublicationState

    /** The server, the session or the platform will not let this device publish. */
    data class Unavailable(val reason: RemoteLocationUnavailableReason) : LocationPublicationState

    /** Every grant this person gave has been revoked or has expired: nothing to publish to. */
    data object Revoked : LocationPublicationState
}

/** How collection is being kept alive while sharing (docs/adr/0040). */
enum class PublishingMode {
    /** Only while a Cirava surface showing location is in front. */
    Foreground,
    /** The person enabled continuous sharing: a location foreground service with its notification. */
    Continuous
}

enum class PauseReason {
    Offline,
    NoFix,
    PowerSave,
    PermissionRestricted,
    ServicesDisabled,
    RateLimited,
    /**
     * Continuous sharing is on but Cirava is not in front, its service is not running, and Android will not let it
     * start one from here without "Allow all the time" (docs/adr/0054). Resumes when Cirava is opened or the
     * resume notification is tapped.
     */
    BackgroundPermissionRequired
}
