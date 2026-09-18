package com.cirava.app.domain.location

/**
 * Why Cirava is collecting location right now — which decides how hard it tries.
 *
 * Only modes with a real implementation exist here. The ones Cirava will eventually
 * need are named in `docs/adr/0010` with the requirements each must meet before it
 * becomes a member of this enum (background sharing, an active trip, safety mode,
 * emergency). An enum value with no engine behind it would compile, render in a
 * settings screen, and be a lie.
 */
enum class CollectionMode {
    /** Nothing is requested from the platform. No listener is registered. */
    Idle,

    /**
     * The person is looking at a Cirava surface that shows their own location.
     * Collection stops the moment that surface leaves the foreground. Never survives
     * process death. Requires foreground location permission only.
     */
    ForegroundUse
}
