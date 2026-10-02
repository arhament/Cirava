package com.cirava.app.features.auth

import android.content.Context
import kotlinx.coroutines.flow.StateFlow
import java.time.Instant

/** What the auth screen can ask for. Bundled so the navigation host's signature stays stable as sign-in grows. */
data class AuthActions(
    val onRequestCode: (String) -> Unit = {},
    val onVerifyCode: (String) -> Unit = {},
    val onUsePasskey: (Context) -> Unit = {},
    val onCancel: () -> Unit = {}
)

/** The account screen's view of its ViewModel; a test can stand in with a fixed state. */
interface AccountHost {
    val uiState: StateFlow<AccountUiState>
    /** Whether the server can wake this phone (docs/adr/0036); shown as one honest line. */
    val pushState: StateFlow<com.cirava.app.domain.notification.PushState>
    val isBusy: StateFlow<Boolean>
    val message: StateFlow<AccountMessage?>
    fun load()
    fun consumeMessage()
    fun revokeSession(sessionId: String, deviceName: String)
    fun signOutEverywhereElse()
    fun addPasskey(activity: Context, name: String)

    /**
     * Takes a context because removing a passkey on the server is only half the job: the credential
     * provider has to be told it is gone, or it offers it forever and every attempt fails with nothing
     * the person can do about it (docs/adr/0046).
     */
    fun removePasskey(activity: Context, credentialId: String)

    /** Every passkey at once, with the same signalling. */
    fun removeAllPasskeys(activity: Context)

    /**
     * Whether a passkey ceremony can work on this build against this server, and if not, why. Null
     * until [checkPasskeySetup] has answered.
     */
    val passkeyReadiness: StateFlow<PasskeyReadiness?>

    fun checkPasskeySetup(context: Context)

    fun deleteAccount(onScheduled: (Instant) -> Unit)
}
