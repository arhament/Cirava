package com.cirava.app.features.auth

import android.content.Context
import androidx.credentials.CreatePublicKeyCredentialRequest
import androidx.credentials.CreatePublicKeyCredentialResponse
import androidx.credentials.CredentialManager
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetPublicKeyCredentialOption
import androidx.credentials.PublicKeyCredential
import androidx.credentials.exceptions.CreateCredentialCancellationException
import androidx.credentials.exceptions.CreateCredentialException
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.NoCredentialException
import com.cirava.app.domain.identity.AuthFailure
import kotlinx.coroutines.CancellationException

/**
 * Runs a WebAuthn ceremony on this device through Android's Credential Manager
 * (ADR 0004): the server's options document goes in verbatim, the credential JSON
 * comes back verbatim, and the server verifies it. Nothing here interprets keys.
 *
 * The ceremony needs an Activity context for its UI; the caller passes one for the
 * duration of the call and nothing is retained.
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
    } catch (e: CreateCredentialCancellationException) {
        Outcome.Failed(AuthFailure.PasskeyCancelled)
    } catch (e: CreateCredentialException) {
        // Includes the "app not verified for this origin" case until Digital Asset Links are published (11e).
        Outcome.Failed(AuthFailure.PasskeyUnavailable)
    }

    suspend fun get(activity: Context, optionsJson: String): Outcome = try {
        val response = CredentialManager.create(activity).getCredential(activity, GetCredentialRequest(listOf(GetPublicKeyCredentialOption(optionsJson))))
        (response.credential as? PublicKeyCredential)?.let { Outcome.Credential(it.authenticationResponseJson) }
            ?: Outcome.Failed(AuthFailure.PasskeyUnavailable)
    } catch (e: CancellationException) {
        throw e
    } catch (e: GetCredentialCancellationException) {
        Outcome.Failed(AuthFailure.PasskeyCancelled)
    } catch (e: NoCredentialException) {
        Outcome.Failed(AuthFailure.PasskeyNotRegistered)
    } catch (e: GetCredentialException) {
        Outcome.Failed(AuthFailure.PasskeyUnavailable)
    }
}
