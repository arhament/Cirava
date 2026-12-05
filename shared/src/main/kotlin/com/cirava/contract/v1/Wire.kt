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
    /**
     * At sign-in, and on every refresh: the install's EC P-256 public key, X.509 SubjectPublicKeyInfo, base64 (audit M1).
     * On refresh it binds a session made before the app had keys; for a session already bound it is ignored.
     */
    const val DEVICE_KEY = "X-Cirava-Device-Key"
    /** On refresh: the device key's ECDSA-SHA256 signature over "cirava-refresh-v1\n{deviceId}\n{refreshToken}", base64 DER. */
    const val REFRESH_PROOF = "X-Cirava-Refresh-Proof"
}

/** What a device signs to prove a refresh is its own (audit M1): one definition, for the app that signs and the server that checks. */
object RefreshProofs {
    /** A fixed label, the device id and the token presented, each on its own line: neither field can run into the other. */
    fun message(deviceId: String, refreshToken: String): ByteArray = "cirava-refresh-v1\n$deviceId\n$refreshToken".toByteArray(Charsets.UTF_8)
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
    /** The credential the device offered is not one this server holds — never registered, or revoked since. */
    const val PASSKEY_UNKNOWN = "PasskeyUnknown"

    /**
     * The credential was verified and refused. Deliberately one reason for every cryptographic
     * failure: which check failed is the server's business, and an attacker learning it gains an
     * oracle over origin, signature and user handle for nothing (docs/adr/0046).
     */
    const val PASSKEY_INVALID = "PasskeyInvalid"

    /**
     * The challenge is spent or timed out, so the ceremony has to start again. Separate from
     * [PASSKEY_INVALID] because it is the one passkey refusal with an obvious next step, and it
     * reveals nothing: the caller supplied the challenge id and the five-minute window is published
     * in the options document they already hold.
     */
    const val PASSKEY_CHALLENGE_EXPIRED = "PasskeyChallengeExpired"
}
