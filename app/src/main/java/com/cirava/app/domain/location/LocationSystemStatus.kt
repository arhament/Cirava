package com.cirava.app.domain.location

/** What the OS has granted this app, read from the actual grant every time. */
enum class LocationPermissionStatus {
    Precise,
    Approximate,
    NotGranted;

    val accuracyMode: LocationAccuracyMode
        get() = when (this) {
            Precise -> LocationAccuracyMode.Precise
            Approximate -> LocationAccuracyMode.Approximate
            NotGranted -> LocationAccuracyMode.Unknown
        }
}

/**
 * A snapshot of everything the platform decides about location on this device.
 * Re-read on every resume, because any of it can change behind the app's back.
 *
 * [backgroundRestricted] and [powerSaveMode] are facts the engine reports rather than
 * fights: Cirava explains a restriction and points at the setting; it never works
 * around one.
 */
data class LocationSystemStatus(
    val permission: LocationPermissionStatus,
    val servicesEnabled: Boolean,
    val backgroundRestricted: Boolean,
    val powerSaveMode: Boolean
)
