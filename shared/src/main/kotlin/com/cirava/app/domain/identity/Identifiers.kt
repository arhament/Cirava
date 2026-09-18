package com.cirava.app.domain.identity

/** Server-issued, opaque. Never derived from an email, phone number, or device. */
@JvmInline
value class AccountId(val value: String) {
    init {
        require(value.isNotBlank()) { "AccountId must not be blank" }
    }
}

/**
 * App-generated identifier for this installation, issued when a session is first
 * created and rotated on sign-out. It exists so a user can recognise and revoke a
 * device, not so anyone can track one: it is not a hardware identifier and is not
 * stable across reinstalls.
 */
@JvmInline
value class DeviceId(val value: String) {
    init {
        require(value.isNotBlank()) { "DeviceId must not be blank" }
    }
}
