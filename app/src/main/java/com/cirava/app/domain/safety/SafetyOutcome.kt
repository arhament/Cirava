package com.cirava.app.domain.safety

import com.cirava.app.domain.permission.DenialReason

/** Every way a safety operation can fail. Typed so UI copy and tests can be exact. */
sealed interface SafetyError {
    data object SessionNotFound : SafetyError
    data object AlertNotFound : SafetyError
    data object CircleNotFound : SafetyError
    data class Denied(val reason: DenialReason) : SafetyError
    data class InvalidSessionTransition(val from: SafetySessionState, val to: SafetySessionState) : SafetyError
    data class InvalidAlertTransition(val from: SafetyAlertState, val to: SafetyAlertState) : SafetyError
    data class InvalidInput(val message: String) : SafetyError

    /** One running session per person: finish or cancel it before starting another. */
    data object SessionAlreadyActive : SafetyError

    /** The store refused to read or write. Never silently ignored. */
    data object StorageUnavailable : SafetyError
}

sealed interface SafetyOutcome<out T> {
    data class Ok<T>(val value: T) : SafetyOutcome<T>
    data class Err(val error: SafetyError) : SafetyOutcome<Nothing>

    val isOk: Boolean get() = this is Ok
}

fun <T> SafetyOutcome<T>.getOrNull(): T? = (this as? SafetyOutcome.Ok)?.value
fun <T> SafetyOutcome<T>.errorOrNull(): SafetyError? = (this as? SafetyOutcome.Err)?.error
