package com.cirava.contract.v1

import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import java.time.Instant

/**
 * The `/v1` wire contract (docs/adr/0032 §5): explicit data both the app and the
 * backend compile against, never a domain object. Additive changes only; a breaking
 * change is a new version beside this one.
 *
 * Every instant on the wire is ISO-8601 in UTC, written by the server's clock.
 */
object InstantIso : KSerializer<Instant> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("com.cirava.contract.v1.Instant", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: Instant) = encoder.encodeString(value.toString())
    override fun deserialize(decoder: Decoder): Instant = Instant.parse(decoder.decodeString())
}

/** Header names the contract relies on. */
object WireHeaders {
    const val REQUEST_ID = "X-Request-Id"
    const val IDEMPOTENCY_KEY = "Idempotency-Key"
    const val AUTHORIZATION = "Authorization"
    const val RETRY_AFTER = "Retry-After"
}

/** Stable error codes; the envelope's `code` field. */
object WireErrorCodes {
    const val UNAUTHORIZED = "Unauthorized"
    const val FORBIDDEN = "Forbidden"
    const val NOT_FOUND = "NotFound"
    const val CONFLICT = "Conflict"
    const val VALIDATION_FAILED = "ValidationFailed"
    const val PAYLOAD_TOO_LARGE = "PayloadTooLarge"
    const val RATE_LIMITED = "RateLimited"
    const val UNAVAILABLE = "Unavailable"
    const val INTERNAL_ERROR = "InternalError"
}

/**
 * Finer reasons under a code, for the client's copy — never for its authorization.
 * A reason is only ever attached where knowing it reveals nothing about anyone else
 * (a wrong code says nothing about whether an account exists).
 */
object WireReasons {
    const val CODE_INVALID = "CodeInvalid"
    const val CODE_EXPIRED = "CodeExpired"
    const val CHALLENGE_EXHAUSTED = "ChallengeExhausted"
    const val SESSION_EXPIRED = "SessionExpired"
    const val SESSION_REVOKED = "SessionRevoked"
    const val ACCOUNT_LOCKED = "AccountLocked"
    const val ACCOUNT_PENDING_DELETION = "AccountPendingDeletion"
    const val PASSKEY_UNKNOWN = "PasskeyUnknown"
    const val PASSKEY_INVALID = "PasskeyInvalid"
}
