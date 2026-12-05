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
) {
    /** Never the tokens: a grant that reaches a log, a crash report or an assertion message must not leak them. */
    override fun toString(): String =
        "SessionGrant(sessionId=$sessionId, deviceId=$deviceId, method=$method, accessToken=<redacted>, accessExpiresAt=$accessExpiresAt, " +
            "refreshToken=<redacted>, refreshExpiresAt=$refreshExpiresAt, issuedAt=$issuedAt)"
}

@Serializable
data class SignInResponse(val session: SessionGrant, val accountCreated: Boolean)

@Serializable
data class RefreshRequest(val refreshToken: String, val deviceId: String) {
    /** Never the token. */
    override fun toString(): String = "RefreshRequest(refreshToken=<redacted>, deviceId=$deviceId)"
}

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

/**
 * What the relying party is configured as, so a phone can say *why* a passkey ceremony will
 * fail instead of shrugging (docs/adr/0046).
 *
 * Unauthenticated, and deliberately so: the sign-in screen is exactly where this is needed, and
 * every field here is already public. The relying-party id is in every options document the server
 * hands any caller; the package and the certificate fingerprints are what
 * `/.well-known/assetlinks.json` exists to publish. So this adds no disclosure — it saves a client
 * from having to parse two other public documents to work out that the deployment is misconfigured.
 *
 * The **fingerprints are listed** rather than counted, because the one diagnostic that matters is a
 * build comparing its own signing certificate against them, and a count cannot answer that.
 */
@Serializable
data class PasskeyConfigurationResponse(
    /** The WebAuthn relying-party id: the host a credential provider will fetch asset links from. */
    val rpId: String,
    val rpName: String,
    /** True when the relying party is a host a credential provider will accept at all — https, and not localhost. */
    val rpIsUsable: Boolean,
    /** The accepted `https://` origins. Never the `android:apk-key-hash:` ones, which [androidOriginCount] counts. */
    val webOrigins: List<String> = emptyList(),
    val androidOriginCount: Int,
    val androidPackage: String,
    /** SHA-256 signing-certificate fingerprints, `AA:BB:…`, exactly as asset links publish them. */
    val certificateFingerprints: List<String> = emptyList(),
    /** True when `/.well-known/assetlinks.json` is served, which happens only with fingerprints configured. */
    val assetLinksPublished: Boolean,
    /**
     * Typed problem codes, never prose: the client owns the wording. Empty means the server's half of
     * the configuration is complete — it says nothing about whether *this* app is associated, which
     * only the app can determine by comparing its own certificate.
     */
    val problems: List<String> = emptyList()
)

/** The problems [PasskeyConfigurationResponse] can report. Codes, so copy lives in the client. */
object PasskeyConfigurationProblems {
    /** The relying-party id is still the `localhost` default: no credential provider can verify it. */
    const val RP_ID_NOT_A_PUBLIC_HOST = "RpIdNotAPublicHost"

    /** An accepted origin is plain HTTP. WebAuthn needs a secure origin. */
    const val ORIGIN_NOT_HTTPS = "OriginNotHttps"

    /** No `android:apk-key-hash:` origin is configured, so no Android build can be a caller. */
    const val NO_ANDROID_ORIGIN = "NoAndroidOrigin"

    /** No signing-certificate fingerprint is configured, so asset links are not published at all. */
    const val NO_CERTIFICATE_FINGERPRINT = "NoCertificateFingerprint"
}

/**
 * What "revoke every passkey" removed. The ids are returned because the client has to tell the
 * credential provider they are unknown now (the Credential Manager signal API), and after the call
 * there is nothing left on the server to ask.
 */
@Serializable
data class PasskeyRevokeAllResponse(val removedCredentialIds: List<String> = emptyList())
