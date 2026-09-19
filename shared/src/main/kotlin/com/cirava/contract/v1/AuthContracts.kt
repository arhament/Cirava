package com.cirava.contract.v1

import kotlinx.serialization.Serializable
import java.time.Instant

/*
 * Identity and session contract (docs/adr/0033).
 *
 * Sign-in is one flow for a new and a returning person: a verified email creates the
 * account the first time and signs into it every time after. Passkeys are enrolled
 * from a signed-in session and then sign in on their own. Every session is bound to
 * the device that made it and carries a short access token plus a rotating refresh
 * token; the client stores both under Keystore protection and sends only the access
 * token on ordinary calls.
 */

/** The device as the person will recognise it in their device list. Never a hardware identifier. */
@Serializable
data class DeviceDescriptor(
    /** App-generated per install, rotated on sign-out; 8–64 of `[A-Za-z0-9_-]`. */
    val deviceId: String,
    /** "Pixel 9", "Xiaomi 14" — what the person would call it; ≤ 64 chars, may be empty. */
    val name: String,
    /** "android"; ≤ 16 chars. */
    val platform: String,
    /** The app's version name, for support; ≤ 32 chars. */
    val appVersion: String
)

@Serializable
data class EmailCodeStartRequest(val email: String, val device: DeviceDescriptor)

/** Always the same shape whether or not the address is known: a code is on its way if the address can receive mail. */
@Serializable
data class EmailCodeStartResponse(val challengeId: String, @Serializable(InstantIso::class) val expiresAt: Instant, val codeLength: Int)

@Serializable
data class EmailCodeVerifyRequest(val challengeId: String, val code: String, val device: DeviceDescriptor)

/** What the client stores. Both tokens are secrets; the client wraps them in `Secret` the moment they arrive. */
@Serializable
data class SessionGrant(
    val sessionId: String,
    val accountId: String,
    val deviceId: String,
    /** "Passkey", "EmailCode" or "Google" — the shared `AuthenticationMethod` name. */
    val method: String,
    val accessToken: String,
    @Serializable(InstantIso::class) val accessExpiresAt: Instant,
    val refreshToken: String,
    @Serializable(InstantIso::class) val refreshExpiresAt: Instant,
    @Serializable(InstantIso::class) val issuedAt: Instant
)

@Serializable
data class SignInResponse(val session: SessionGrant, val accountCreated: Boolean)

@Serializable
data class RefreshRequest(val refreshToken: String, val deviceId: String)

@Serializable
data class RefreshResponse(val session: SessionGrant)

/** A signed-in device as the account holder sees it. */
@Serializable
data class SessionSummary(
    val sessionId: String,
    val deviceId: String,
    val deviceName: String,
    val platform: String,
    val method: String,
    @Serializable(InstantIso::class) val createdAt: Instant,
    @Serializable(InstantIso::class) val lastSeenAt: Instant,
    val current: Boolean
)

@Serializable
data class SessionsResponse(val sessions: List<SessionSummary>)

@Serializable
data class RevokeAllRequest(val keepCurrent: Boolean = true)

@Serializable
data class RevokeAllResponse(val revoked: Int)

@Serializable
data class PasskeySummary(
    val credentialId: String,
    val name: String,
    @Serializable(InstantIso::class) val createdAt: Instant,
    @Serializable(InstantIso::class) val lastUsedAt: Instant?,
    val backedUp: Boolean
)

@Serializable
data class AccountResponse(
    val accountId: String,
    val email: String,
    /** "Active", "Locked", "PendingDeletion". */
    val state: String,
    @Serializable(InstantIso::class) val createdAt: Instant,
    @Serializable(InstantIso::class) val deletionScheduledFor: Instant?,
    val passkeys: List<PasskeySummary>
)

@Serializable
data class DeleteAccountResponse(@Serializable(InstantIso::class) val deletionScheduledFor: Instant)

/** One line of the person's own security history. Nothing here describes anyone else. */
@Serializable
data class AuditEntry(
    val kind: String,
    @Serializable(InstantIso::class) val at: Instant,
    val deviceName: String?,
    val method: String?
)

@Serializable
data class AuditResponse(val entries: List<AuditEntry>)

/*
 * Passkeys. The option and credential documents are the WebAuthn JSON forms that
 * Android's Credential Manager produces and consumes verbatim, so they travel as
 * opaque JSON strings: the server builds and verifies them, the app only relays.
 */

@Serializable
data class PasskeyRegistrationOptionsResponse(val challengeId: String, val optionsJson: String)

@Serializable
data class PasskeyRegistrationRequest(val challengeId: String, val credentialJson: String, val name: String)

@Serializable
data class PasskeyRegistrationResponse(val passkey: PasskeySummary)

@Serializable
data class PasskeyAuthenticationOptionsRequest(val device: DeviceDescriptor)

@Serializable
data class PasskeyAuthenticationOptionsResponse(val challengeId: String, val optionsJson: String)

@Serializable
data class PasskeyAuthenticationRequest(val challengeId: String, val credentialJson: String, val device: DeviceDescriptor)

@Serializable
data class PasskeyRenameRequest(val name: String)
