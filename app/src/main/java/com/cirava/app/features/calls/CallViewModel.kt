package com.cirava.app.features.calls

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cirava.app.data.calls.WebRtcCallMedia
import com.cirava.app.domain.assistant.PersonLabels
import com.cirava.app.domain.calls.CallController
import com.cirava.app.domain.calls.CallState
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.SessionState
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

/** The call screen's window onto the one call this phone can be in (docs/adr/0050). */
@HiltViewModel
class CallViewModel @Inject constructor(
    private val controller: CallController,
    private val media: WebRtcCallMedia.Factory,
    private val labels: PersonLabels,
    private val identity: IdentityRepository
) : ViewModel() {
    val state: StateFlow<CallState> = controller.state
    val available: Boolean get() = controller.available
    /** The live media, for video renderers. */
    val currentMedia: StateFlow<WebRtcCallMedia?> = media.current.asStateFlow()

    private val mutableNames = MutableStateFlow<Map<String, String>>(emptyMap())
    val names: StateFlow<Map<String, String>> = mutableNames.asStateFlow()

    val me: String? get() = (identity.sessionState.value as? SessionState.Authenticated)?.session?.accountId?.value

    init {
        viewModelScope.launch {
            val account = (identity.sessionState.value as? SessionState.Authenticated)?.session?.accountId ?: return@launch
            mutableNames.value = runCatching { labels.labelsFor(account) }.getOrDefault(emptyMap()).mapKeys { it.key.value }
        }
    }

    fun place(conversationId: String, video: Boolean) = controller.place(conversationId, video)
    fun accept() = controller.accept()
    fun decline() = controller.decline()
    fun hangUp() = controller.hangUp()
    fun toggleMute() = controller.toggleMute()
    fun toggleSpeaker() = controller.toggleSpeaker()
    fun toggleCamera() = controller.toggleCamera()
    fun dismiss() = controller.dismiss()
}
