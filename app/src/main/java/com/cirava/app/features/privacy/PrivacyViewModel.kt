package com.cirava.app.features.privacy

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cirava.app.data.privacy.PrivacyGateway
import com.cirava.app.data.privacy.PrivacyResult
import com.cirava.contract.v1.PrivacySummaryResponse
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.Optional
import javax.inject.Inject

sealed interface PrivacyState {
    data object NoBackend : PrivacyState
    data object Loading : PrivacyState
    data object Unreachable : PrivacyState
    data class Content(val summary: PrivacySummaryResponse, val busy: Boolean = false) : PrivacyState
}

/**
 * Privacy & data (docs/adr/0051): what the server keeps, the whole of it as a download, and deleting
 * the location trail. Every figure on the screen is the server's answer, read when the screen opens;
 * nothing is said to be deleted until the server says it was.
 */
@HiltViewModel
class PrivacyViewModel @Inject constructor(gateway: Optional<PrivacyGateway>) : ViewModel() {
    private val gateway: PrivacyGateway? = gateway.orElse(null)
    private val mutableState = MutableStateFlow<PrivacyState>(if (this.gateway == null) PrivacyState.NoBackend else PrivacyState.Loading)
    val state: StateFlow<PrivacyState> = mutableState.asStateFlow()

    private val mutableMessage = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = mutableMessage.asStateFlow()

    fun refresh() {
        val gateway = gateway ?: return
        viewModelScope.launch {
            mutableState.value = when (val r = gateway.summary()) {
                is PrivacyResult.Ok -> PrivacyState.Content(r.value)
                is PrivacyResult.Refused -> { mutableMessage.value = r.message; PrivacyState.Unreachable }
                PrivacyResult.Unreachable -> PrivacyState.Unreachable
            }
        }
    }

    /**
     * Fetches the export and hands it to [write], which saves it where the person chose. Says it was
     * saved only after [write] returned without failing.
     */
    fun export(write: suspend (String) -> Unit) {
        val gateway = gateway ?: return
        busy(true)
        viewModelScope.launch {
            mutableMessage.value = when (val r = gateway.export()) {
                is PrivacyResult.Ok -> runCatching { write(r.value) }.fold(
                    onSuccess = { "Your data was saved." },
                    onFailure = { "Your data was downloaded but couldn't be saved there. Try another place." }
                )
                is PrivacyResult.Refused -> r.message
                PrivacyResult.Unreachable -> "Cirava couldn't be reached, so nothing was downloaded."
            }
            busy(false)
        }
    }

    fun deleteLocationData() {
        val gateway = gateway ?: return
        busy(true)
        viewModelScope.launch {
            mutableMessage.value = when (val r = gateway.deleteLocationData()) {
                is PrivacyResult.Ok -> "Your location trail and latest point were deleted from Cirava's server."
                is PrivacyResult.Refused -> r.message
                PrivacyResult.Unreachable -> "Cirava couldn't be reached, so nothing was deleted."
            }
            refresh()
        }
    }

    fun consumeMessage() { mutableMessage.value = null }

    private fun busy(on: Boolean) = mutableState.update { (it as? PrivacyState.Content)?.copy(busy = on) ?: it }
}
