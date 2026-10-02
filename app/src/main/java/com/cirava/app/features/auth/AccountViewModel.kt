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

    private val readiness = MutableStateFlow<PasskeyReadiness?>(null)
    override val passkeyReadiness: StateFlow<PasskeyReadiness?> = readiness.asStateFlow()

    /** The server's relying-party configuration, fetched at most once per view model. */
    private var configuration: com.cirava.contract.v1.PasskeyConfigurationResponse? = null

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
                // The same words the sign-in screen uses, from the same place (docs/adr/0046).
                is PasskeyCeremonyRunner.Outcome.Failed -> AccountMessage.Problem(
                    listOfNotNull(AuthCopy.headline(outcome.reason), AuthCopy.detail(outcome.reason)).joinToString(". ")
                )
                is PasskeyCeremonyRunner.Outcome.Credential ->
                    accounts.completePasskeyRegistration(start.value.challengeId, outcome.json, name).problem() ?: AccountMessage.Info("Passkey added.")
            }
            else -> start.problem()
        }
    }

    /**
     * Removes it on the server, then tells the credential provider it is unknown (docs/adr/0046).
     *
     * The order matters and is not interchangeable: the server is the authority, so it goes first, and
     * a signal that fails must not make a completed revocation look like an error. The relying-party id
     * comes from the server's own configuration rather than a constant, so this cannot signal against a
     * host the server is not using — and if it is unknown, the signal is skipped rather than guessed.
     */
    override fun removePasskey(activity: Context, credentialId: String) = act {
        val outcome = accounts.removePasskey(credentialId)
        if (outcome is AccountOutcome.Ok) relyingParty()?.let { passkeys.signalUnknown(activity, it, credentialId) }
        outcome.problem() ?: AccountMessage.Info("Passkey removed.")
    }

    override fun removeAllPasskeys(activity: Context) = act {
        when (val r = accounts.removeAllPasskeys()) {
            is AccountOutcome.Ok -> {
                val rp = relyingParty()
                if (rp != null) {
                    r.value.forEach { passkeys.signalUnknown(activity, rp, it) }
                    // And the empty set, so a provider holding anything else drops it too.
                    accountId()?.let { passkeys.signalAccepted(activity, rp, it, emptyList()) }
                }
                if (r.value.isEmpty()) AccountMessage.Info("There were no passkeys to remove.")
                else AccountMessage.Info("Removed ${r.value.size} passkey${if (r.value.size == 1) "" else "s"}.")
            }
            else -> r.problem()
        }
    }

    override fun checkPasskeySetup(context: Context) {
        viewModelScope.launch {
            serial.withLock {
                val config = accounts.passkeyConfiguration()
                if (config is AccountOutcome.Ok) {
                    configuration = config.value
                    readiness.value = PasskeyReadiness.of(config.value, PasskeySigning.of(context))
                } else {
                    messages.value = config.problem()
                }
            }
        }
    }

    /** The server's relying-party id, fetched once and cached. Null when the server cannot be asked. */
    private suspend fun relyingParty(): String? {
        configuration?.let { return it.rpId.takeIf { id -> id.isNotBlank() } }
        val fetched = accounts.passkeyConfiguration()
        if (fetched is AccountOutcome.Ok) configuration = fetched.value
        return configuration?.rpId?.takeIf { it.isNotBlank() }
    }

    /** The account id, for the accepted-ids signal. Read from whatever the screen already loaded. */
    private fun accountId(): String? = (state.value as? AccountUiState.Content)?.account?.accountId?.value

    /** Deletion revokes this session too; the gate routes to the auth screen, which explains the grace period. */
    override fun deleteAccount(onScheduled: (Instant) -> Unit) = act {
        when (val r = accounts.requestDeletion()) {
            is AccountOutcome.Ok -> { onScheduled(r.value); null }
            else -> r.problem()
        }
    }
}
