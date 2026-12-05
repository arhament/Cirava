package com.cirava.app.data.identity

import com.cirava.app.core.security.Secret
import com.cirava.contract.v1.AccountResponse
import com.cirava.contract.v1.AuditResponse
import com.cirava.contract.v1.DeleteAccountResponse
import com.cirava.contract.v1.DeviceDescriptor
import com.cirava.contract.v1.EmailCodeStartResponse
import com.cirava.contract.v1.PasskeyAuthenticationOptionsResponse
import com.cirava.contract.v1.PasskeyRegistrationOptionsResponse
import com.cirava.contract.v1.PasskeyRegistrationResponse
import com.cirava.contract.v1.RefreshResponse
import com.cirava.contract.v1.RevokeAllResponse
import com.cirava.contract.v1.SessionsResponse
import com.cirava.contract.v1.SignInResponse

/**
 * The identity contract as the app calls it (docs/adr/0033). One method per `/v1`
 * route, taking the secrets it needs as [Secret]s and never keeping them. The
 * implementation is a transport; the repository owns state, storage and refresh.
 */
interface IdentityApi {
    suspend fun startEmail(email: String, device: DeviceDescriptor): ApiResult<EmailCodeStartResponse>
    /** [deviceKey]: this install's public key for the new device id, binding the session to it (audit M1); null sends none. */
    suspend fun verifyEmail(challengeId: String, code: String, device: DeviceDescriptor, deviceKey: String? = null): ApiResult<SignInResponse>
    /** [proof]: the device key and its signature over this refresh; null for an install that has no key. */
    suspend fun refresh(refreshToken: Secret, deviceId: String, proof: RefreshProof? = null): ApiResult<RefreshResponse>
    suspend fun logout(accessToken: Secret): ApiResult<Unit>

    suspend fun account(accessToken: Secret): ApiResult<AccountResponse>
    suspend fun sessions(accessToken: Secret): ApiResult<SessionsResponse>
    suspend fun revokeSession(accessToken: Secret, sessionId: String): ApiResult<Unit>
    suspend fun revokeAllSessions(accessToken: Secret, keepCurrent: Boolean): ApiResult<RevokeAllResponse>
    suspend fun deleteAccount(accessToken: Secret): ApiResult<DeleteAccountResponse>
    suspend fun audit(accessToken: Secret): ApiResult<AuditResponse>

    suspend fun passkeyRegistrationOptions(accessToken: Secret): ApiResult<PasskeyRegistrationOptionsResponse>
    suspend fun registerPasskey(accessToken: Secret, challengeId: String, credentialJson: String, name: String): ApiResult<PasskeyRegistrationResponse>
    suspend fun passkeyAuthenticationOptions(device: DeviceDescriptor): ApiResult<PasskeyAuthenticationOptionsResponse>
    suspend fun authenticatePasskey(challengeId: String, credentialJson: String, device: DeviceDescriptor, deviceKey: String? = null): ApiResult<SignInResponse>
    suspend fun renamePasskey(accessToken: Secret, credentialId: String, name: String): ApiResult<Unit>
    suspend fun removePasskey(accessToken: Secret, credentialId: String): ApiResult<Unit>
    suspend fun removeAllPasskeys(accessToken: Secret): ApiResult<com.cirava.contract.v1.PasskeyRevokeAllResponse>

    /** Unauthenticated: the sign-in screen needs it before there is a session (docs/adr/0046). */
    suspend fun passkeyConfiguration(): ApiResult<com.cirava.contract.v1.PasskeyConfigurationResponse>
}

/** What a call produced: the value, the server's envelope, or no answer at all. */
sealed interface ApiResult<out T> {
    data class Ok<T>(val value: T) : ApiResult<T>

    /** The server answered with the error envelope: a stable [code], an optional finer [reason]. */
    data class Refused(val status: Int, val code: String, val reason: String?, val message: String, val retryAfterSeconds: Long?) : ApiResult<Nothing>

    /** No usable answer: no route, a timeout, a malformed body. Never a decision about the session. */
    data class Unreachable(val cause: Throwable) : ApiResult<Nothing>
}
