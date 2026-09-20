package com.cirava.app.features.auth

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cirava.app.domain.identity.AccountOutcome
import com.cirava.app.domain.identity.AccountRepository
import com.cirava.app.domain.identity.AccountSummary
import com.cirava.app.domain.identity.AuthFailure
import com.cirava.app.domain.identity.DeviceSession
import com.cirava.app.domain.identity.SecurityEvent
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import javax.inject.Inject

/** The account area: what the server says about this person's account, devices and passkeys, and every action on them. */
sealed interface AccountUiState {
    data object Loading : AccountUiState
    data class Content(val account: AccountSummary, val sessions: List<DeviceSession>, val history: List<SecurityEvent>) : AccountUiState
    /** No route to the service; nothing is shown as known. */
    data object Offline : AccountUiState
    data class Failed(val message: String) : AccountUiState
}

/** One-line outcomes for the snackbar; the screen re-loads after any that changed state. */
sealed interface AccountMessage {
    data class Info(val text: String) : AccountMessage
    data class Problem(val text: String) : AccountMessage
}

@HiltViewModel
class AccountViewModel @Inject constructor(private val accounts: AccountRepository, push: com.cirava.app.domain.notification.RemotePushDelivery) : ViewModel(), AccountHost {

    private val state = MutableStateFlow<AccountUiState>(AccountUiState.Loading)
    override val uiState: StateFlow<AccountUiState> = state.asStateFlow()
    override val pushState: StateFlow<com.cirava.app.domain.notification.PushState> = push.state

    private val messages = MutableStateFlow<AccountMessage?>(null)
    override val message: StateFlow<AccountMessage?> = messages.asStateFlow()

    private val busy = MutableStateFlow(false)
    override val isBusy: StateFlow<Boolean> = busy.asStateFlow()

    private val passkeys = PasskeyCeremonyRunner()
    private val serial = Mutex()

    override fun load() {
        viewModelScope.launch { serial.withLock { reload() } }
    }

    private suspend fun reload() {
        val account = accounts.account()
        val sessions = accounts.sessions()
        val history = accounts.securityHistory()
        state.value = when {
            account is AccountOutcome.Ok && sessions is AccountOutcome.Ok && history is AccountOutcome.Ok ->
                AccountUiState.Content(account.value, sessions.value, history.value)
            listOf(account, sessions, history).any { it is AccountOutcome.Offline } -> AccountUiState.Offline
            listOf(account, sessions, history).any { it is AccountOutcome.SignedOut } -> AccountUiState.Loading // the gate is about to route away
            else -> AccountUiState.Failed((listOf(account, sessions, history).firstOrNull { it is AccountOutcome.Failed } as? AccountOutcome.Failed)?.message ?: "Something went wrong.")
        }
    }

    override fun consumeMessage() { messages.value = null }

    private fun act(block: suspend () -> AccountMessage?) {
        viewModelScope.launch {
            serial.withLock {
                busy.value = true
                try {
                    block()?.let { messages.value = it }
                    reload()
                } finally {
                    busy.value = false
                }
            }
        }
    }

    private fun <T> AccountOutcome<T>.problem(): AccountMessage? = when (this) {
        is AccountOutcome.Ok -> null
        AccountOutcome.Offline -> AccountMessage.Problem("Couldn't reach Cirava. Nothing changed.")
        AccountOutcome.SignedOut -> AccountMessage.Problem("You're no longer signed in.")
        is AccountOutcome.Failed -> AccountMessage.Problem(message)
    }

    override fun revokeSession(sessionId: String, deviceName: String) = act {
        accounts.revokeSession(sessionId).problem() ?: AccountMessage.Info("Signed out $deviceName.")
    }

    override fun signOutEverywhereElse() = act {
        when (val r = accounts.revokeOtherSessions()) {
            is AccountOutcome.Ok -> AccountMessage.Info(if (r.value == 0) "No other devices were signed in." else "Signed out ${r.value} other device${if (r.value == 1) "" else "s"}.")
            else -> r.problem()
        }
    }

    override fun addPasskey(activity: Context, name: String) = act {
        when (val start = accounts.startPasskeyRegistration()) {
            is AccountOutcome.Ok -> when (val outcome = passkeys.create(activity, start.value.optionsJson)) {
                is PasskeyCeremonyRunner.Outcome.Failed -> AccountMessage.Problem(
                    when (outcome.reason) {
                        AuthFailure.PasskeyCancelled -> "Passkey setup was cancelled."
                        AuthFailure.PasskeyUnavailable -> "This device can't create a Cirava passkey yet."
                        else -> "Passkey setup didn't complete."
                    }
                )
                is PasskeyCeremonyRunner.Outcome.Credential ->
                    accounts.completePasskeyRegistration(start.value.challengeId, outcome.json, name).problem() ?: AccountMessage.Info("Passkey added.")
            }
            else -> start.problem()
        }
    }

    override fun removePasskey(credentialId: String) = act { accounts.removePasskey(credentialId).problem() ?: AccountMessage.Info("Passkey removed.") }

    /** Deletion revokes this session too; the gate routes to the auth screen, which explains the grace period. */
    override fun deleteAccount(onScheduled: (Instant) -> Unit) = act {
        when (val r = accounts.requestDeletion()) {
            is AccountOutcome.Ok -> { onScheduled(r.value); null }
            else -> r.problem()
        }
    }
}
