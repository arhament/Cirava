package com.cirava.app.features.auth

import android.content.Context
import androidx.credentials.CreatePublicKeyCredentialRequest
import androidx.credentials.CreatePublicKeyCredentialResponse
import androidx.credentials.CredentialManager
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetPublicKeyCredentialOption
import androidx.credentials.PublicKeyCredential
import androidx.credentials.SignalAllAcceptedCredentialIdsRequest
import androidx.credentials.SignalUnknownCredentialRequest
import androidx.credentials.exceptions.CreateCredentialCancellationException
import androidx.credentials.exceptions.CreateCredentialException
import androidx.credentials.exceptions.CreateCredentialInterruptedException
import androidx.credentials.exceptions.CreateCredentialNoCreateOptionException
import androidx.credentials.exceptions.CreateCredentialProviderConfigurationException
import androidx.credentials.exceptions.CreateCredentialUnsupportedException
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.GetCredentialInterruptedException
import androidx.credentials.exceptions.GetCredentialProviderConfigurationException
import androidx.credentials.exceptions.GetCredentialUnsupportedException
import androidx.credentials.exceptions.NoCredentialException
import androidx.credentials.exceptions.domerrors.ConstraintError
import androidx.credentials.exceptions.domerrors.InvalidStateError
import androidx.credentials.exceptions.domerrors.NotAllowedError
import androidx.credentials.exceptions.domerrors.NotSupportedError
import androidx.credentials.exceptions.domerrors.SecurityError
import androidx.credentials.exceptions.publickeycredential.CreatePublicKeyCredentialDomException
import androidx.credentials.exceptions.publickeycredential.GetPublicKeyCredentialDomException
import com.cirava.app.domain.identity.AuthFailure
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Runs a WebAuthn ceremony on this device through Android's Credential Manager
 * (ADR 0004, 0046): the server's options document goes in verbatim, the credential JSON
 * comes back verbatim, and the server verifies it. Nothing here interprets keys.
 *
 * The ceremony needs an Activity context for its UI; the caller passes one for the
 * duration of the call and nothing is retained.
 *
 * **Every failure is classified.** This used to catch `CreateCredentialException` and
 * `GetCredentialException` wholesale and answer `PasskeyUnavailable` for all of them, so "there is no
 * credential provider", "this build is not associated with the relying party", "the screen-lock check
 * failed" and "the server said no" were one message: *"Passkeys aren't available on this device yet."*
 * That is not only unhelpful — a misconfigured relying party then takes a repository audit to find
 * instead of being legible from the screen. `SecurityError` in particular is the association failure,
 * and it is the one every misconfigured deployment produces first.
 */
class PasskeyCeremonyRunner {

    sealed interface Outcome {
        data class Credential(val json: String) : Outcome
        data class Failed(val reason: AuthFailure) : Outcome
    }

    suspend fun create(activity: Context, optionsJson: String): Outcome = try {
        val response = CredentialManager.create(activity).createCredential(activity, CreatePublicKeyCredentialRequest(optionsJson))
        (response as? CreatePublicKeyCredentialResponse)?.let { Outcome.Credential(it.registrationResponseJson) }
            ?: Outcome.Failed(AuthFailure.PasskeyUnavailable)
    } catch (e: CancellationException) {
        throw e
    } catch (e: CreateCredentialException) {
        Outcome.Failed(classifyCreate(e))
    }

    suspend fun get(activity: Context, optionsJson: String): Outcome = try {
        val response = CredentialManager.create(activity).getCredential(activity, GetCredentialRequest(listOf(GetPublicKeyCredentialOption(optionsJson))))
        (response.credential as? PublicKeyCredential)?.let { Outcome.Credential(it.authenticationResponseJson) }
            ?: Outcome.Failed(AuthFailure.PasskeyUnavailable)
    } catch (e: CancellationException) {
        throw e
    } catch (e: GetCredentialException) {
        Outcome.Failed(classifyGet(e))
    }

    /**
     * Tells the credential provider a credential it is offering no longer exists (docs/adr/0046).
     *
     * Without this, a passkey removed on the server — or an account deleted — keeps appearing in the
     * system sheet forever, and choosing it fails every time with no way for the person to clear it.
     * Best-effort by design: a provider that does not support signalling, or refuses, must not turn a
     * successful revocation into a visible error. The revocation already happened on the server.
     */
    suspend fun signalUnknown(activity: Context, rpId: String, credentialId: String) {
        runCatching {
            CredentialManager.create(activity).signalCredentialState(
                SignalUnknownCredentialRequest(unknownCredentialJson(rpId, credentialId))
            )
        }
    }

    /**
     * Tells the provider the complete set of credentials this account still has, so anything it holds
     * beyond that set can be dropped. Used after "revoke all" and after a passkey list is refreshed.
     */
    suspend fun signalAccepted(activity: Context, rpId: String, userId: String, credentialIds: List<String>) {
        runCatching {
            CredentialManager.create(activity).signalCredentialState(
                SignalAllAcceptedCredentialIdsRequest(acceptedIdsJson(rpId, userId, credentialIds))
            )
        }
    }

    private fun classifyCreate(e: CreateCredentialException): AuthFailure = when (e) {
        is CreateCredentialCancellationException -> AuthFailure.PasskeyCancelled
        is CreateCredentialInterruptedException -> AuthFailure.PasskeyInterrupted
        is CreateCredentialProviderConfigurationException -> AuthFailure.PasskeyNoProvider
        is CreateCredentialNoCreateOptionException -> AuthFailure.PasskeyNoProvider
        is CreateCredentialUnsupportedException -> AuthFailure.PasskeyUnavailable
        is CreatePublicKeyCredentialDomException -> when (e.domError) {
            // The provider could not verify that this package and signing certificate may act for the
            // relying party: asset links missing, unreachable, or without this build's fingerprint.
            is SecurityError -> AuthFailure.PasskeyAppNotAssociated
            // The authenticator cannot satisfy the requirements — in practice a device with no screen
            // lock being asked for user verification.
            is ConstraintError -> AuthFailure.PasskeyScreenLockNeeded
            // `excludeCredentials` matched: this device already holds a passkey for this account.
            is InvalidStateError -> AuthFailure.PasskeyAlreadyOnThisDevice
            is NotSupportedError -> AuthFailure.PasskeyUnavailable
            // The person, or the platform on their behalf, declined. Not an error to explain away.
            is NotAllowedError -> AuthFailure.PasskeyCancelled
            else -> AuthFailure.PasskeyUnavailable
        }
        else -> AuthFailure.PasskeyUnavailable
    }

    private fun classifyGet(e: GetCredentialException): AuthFailure = when (e) {
        is GetCredentialCancellationException -> AuthFailure.PasskeyCancelled
        is GetCredentialInterruptedException -> AuthFailure.PasskeyInterrupted
        is NoCredentialException -> AuthFailure.PasskeyNotRegistered
        is GetCredentialProviderConfigurationException -> AuthFailure.PasskeyNoProvider
        is GetCredentialUnsupportedException -> AuthFailure.PasskeyUnavailable
        is GetPublicKeyCredentialDomException -> when (e.domError) {
            is SecurityError -> AuthFailure.PasskeyAppNotAssociated
            is ConstraintError -> AuthFailure.PasskeyScreenLockNeeded
            is NotAllowedError -> AuthFailure.PasskeyCancelled
            is NotSupportedError -> AuthFailure.PasskeyUnavailable
            else -> AuthFailure.PasskeyUnavailable
        }
        else -> AuthFailure.PasskeyUnavailable
    }

    companion object {
        /**
         * The relying-party id the server put in an options document, for the signal calls — which need
         * it and have no other source. Read rather than configured, so the app cannot signal against a
         * host the server is not actually using. Null when the document is not what we expect, in which
         * case signalling is skipped rather than guessed.
         */
        fun rpIdOf(optionsJson: String): String? = runCatching {
            val root = Json.parseToJsonElement(optionsJson).jsonObject
            val nested = (root["rp"] as? JsonObject)?.get("id")?.jsonPrimitive?.contentOrNull
            nested?.takeIf { it.isNotEmpty() } ?: root["rpId"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() }
        }.getOrNull()

        /**
         * The request document for [signalAccepted]. Built here rather than inline so a unit test can
         * assert its shape: the signal API takes a JSON string, so a wrong key name would fail silently
         * at runtime and leave stale credentials on every device.
         */
        internal fun acceptedIdsJson(rpId: String, userId: String, credentialIds: List<String>): String =
            Json.encodeToString(
                JsonObject.serializer(),
                JsonObject(
                    mapOf(
                        "rpId" to JsonPrimitive(rpId),
                        "userId" to JsonPrimitive(userId),
                        "allAcceptedCredentialIds" to JsonArray(credentialIds.map { JsonPrimitive(it) })
                    )
                )
            )

        /** The request document for [signalUnknown]. Same reason as [acceptedIdsJson]. */
        internal fun unknownCredentialJson(rpId: String, credentialId: String): String =
            Json.encodeToString(
                JsonObject.serializer(),
                JsonObject(mapOf("rpId" to JsonPrimitive(rpId), "credentialId" to JsonPrimitive(credentialId)))
            )
    }
}
