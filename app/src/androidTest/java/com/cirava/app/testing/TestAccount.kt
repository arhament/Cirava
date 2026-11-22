package com.cirava.app.testing

import android.content.Context
import com.cirava.app.features.auth.AccountHost
import com.cirava.app.features.auth.AccountMessage
import com.cirava.app.features.auth.AccountUiState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.time.Instant

/**
 * A fixed account area for screens that only need a signed-in subject. Reports
 * [AccountUiState.Offline] by default — the honest state for a test with no backend —
 * and records what was asked of it.
 */
object TestAccount {
    class Host(initial: AccountUiState = AccountUiState.Offline) : AccountHost {
        val actions = mutableListOf<String>()
        override val uiState = MutableStateFlow(initial)
        override val pushState: StateFlow<com.cirava.app.domain.notification.PushState> = MutableStateFlow(com.cirava.app.domain.notification.PushState.Unavailable(com.cirava.app.core.text.UiText.Raw("This build has no push settings")))
        override val isBusy: StateFlow<Boolean> = MutableStateFlow(false)
        override val message = MutableStateFlow<AccountMessage?>(null)
        override fun load() { actions += "load" }
        override fun consumeMessage() { message.value = null }
        override fun revokeSession(sessionId: String, deviceName: String) { actions += "revoke:$sessionId" }
        override fun signOutEverywhereElse() { actions += "revokeOthers" }
        override fun addPasskey(activity: Context, name: String) { actions += "addPasskey" }
        override fun removePasskey(activity: Context, credentialId: String) { actions += "removePasskey:$credentialId" }
        override fun removeAllPasskeys(activity: Context) { actions += "removeAllPasskeys" }

        /** Null until [checkPasskeySetup] is asked, like the real thing: the sign-in path must not depend on it. */
        override val passkeyReadiness = MutableStateFlow<com.cirava.app.features.auth.PasskeyReadiness?>(null)
        override fun checkPasskeySetup(context: Context) { actions += "checkPasskeySetup" }
        override fun deleteAccount(onScheduled: (Instant) -> Unit) { actions += "delete" }
    }

    fun host(initial: AccountUiState = AccountUiState.Offline) = Host(initial)
}
