package com.cirava.app.domain.location

/**
 * Whether a location can be seen at all, and if not, *why not*.
 *
 * This axis is deliberately separate from [LocationFreshness]. Availability answers
 * "can I see them, and on what terms"; freshness answers "how old is what I have".
 * Combining them into one enum would make honest states unrepresentable — the important
 * case being [Available] data that is nonetheless [LocationFreshness.Stale].
 *
 * The distinction between [NotShared], [Offline] and [PermissionRestricted] is a trust
 * requirement, not a UI detail. "They chose to stop sharing", "their phone is
 * unreachable" and "the OS is withholding this" are three different facts, and
 * flattening them would let Cirava imply a person is hiding when their battery died.
 */
sealed interface LocationAvailability {

    /** A fix is available. Its age is classified separately via [LocationFreshness]. */
    data class Available(val sample: LocationSample) : LocationAvailability

    /**
     * The device is unreachable. [lastKnown] may still exist, in which case the UI shows
     * it explicitly as a last-known position with its own age — never as current.
     */
    data class Offline(val lastKnown: LocationSample?) : LocationAvailability

    /** The person has deliberately stopped sharing. A choice, not a failure. */
    data object NotShared : LocationAvailability

    /** The OS is limiting what we may collect. Actionable, and not the person's doing. */
    data class PermissionRestricted(val restriction: LocationRestriction) : LocationAvailability

    /** No fix has ever been recorded for this member. */
    data object NeverAvailable : LocationAvailability
}

/**
 * Why the platform is withholding precise or background location. Each maps to
 * different remediation guidance, so they are modelled distinctly rather than as one
 * generic "permission problem".
 */
enum class LocationRestriction {
    ForegroundOnly,
    CoarseOnly,
    LocationServicesDisabled,
    BackgroundRestricted,
    Denied
}
