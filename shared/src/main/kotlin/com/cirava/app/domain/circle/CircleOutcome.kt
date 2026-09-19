package com.cirava.app.domain.circle

import com.cirava.app.domain.permission.DenialReason

/** Every way a circle operation can fail. Typed so UI copy and tests can be exact. */
sealed interface CircleError {
    data object CircleNotFound : CircleError
    data object MembershipNotFound : CircleError
    data object GrantNotFound : CircleError
    data class Denied(val reason: DenialReason) : CircleError
    data class InvalidMembershipTransition(val from: MembershipState, val to: MembershipState) : CircleError
    data class InvalidInvitationTransition(val from: InvitationState, val to: InvitationState) : CircleError
    data class InvitationRejected(val reason: InvitationRejection) : CircleError
    data class InvalidInput(val message: String) : CircleError

    /** The server could not be reached; nothing changed, and nothing local pretends otherwise (docs/adr/0034). */
    data object Unavailable : CircleError
}

sealed interface CircleOutcome<out T> {
    data class Ok<T>(val value: T) : CircleOutcome<T>
    data class Err(val error: CircleError) : CircleOutcome<Nothing>

    val isOk: Boolean get() = this is Ok
}

fun <T> CircleOutcome<T>.getOrNull(): T? = (this as? CircleOutcome.Ok)?.value
fun <T> CircleOutcome<T>.errorOrNull(): CircleError? = (this as? CircleOutcome.Err)?.error
