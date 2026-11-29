package com.cirava.app.features.you

import com.cirava.app.core.text.UiText
import com.cirava.app.core.text.res
import com.cirava.app.R
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cirava.app.data.people.PeopleDirectory
import com.cirava.app.domain.circle.CircleRepository
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.notification.AppForegroundState
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Keeps [com.cirava.app.domain.identity.PersonNames] filled while someone is signed in, and edits
 * this person's own display name (docs/adr/0053).
 */
@HiltViewModel
class PeopleViewModel @Inject constructor(
    private val directory: PeopleDirectory,
    private val blocks: com.cirava.app.data.trust.BlockDirectory,
    private val terms: com.cirava.app.data.trust.TermsDirectory,
    identity: IdentityRepository,
    circles: CircleRepository,
    foreground: AppForegroundState
) : ViewModel() {
    val ownName: StateFlow<String?> = directory.ownName
    val editable: Boolean get() = directory.available

    private val mutableMessage = MutableStateFlow<UiText?>(null)
    val message: StateFlow<UiText?> = mutableMessage.asStateFlow()

    init {
        viewModelScope.launch {
            identity.sessionState.map { (it as? SessionState.Authenticated)?.session?.accountId }.distinctUntilChanged().collectLatest { me ->
                if (me == null) { directory.clear(); blocks.clear(); terms.clear(); return@collectLatest }
                // Read again whenever anybody's standing changes, and on coming back to the app, where a name
                // may have been chosen meanwhile. Until 2026-11-24 this followed the list of circles only: the
                // person just confirmed stayed "Member b1db57" until Cirava was restarted.
                combine(PeopleDirectory.standings(circles, me), foreground.isForeground) { s, f -> s to f }.distinctUntilChanged().collectLatest { (_, inForeground) ->
                    if (inForeground) { directory.refresh(); blocks.refresh(); runCatching { terms.refresh() } }
                }
            }
        }
    }

    /** Whether this person has a photo now; the "Remove" choice depends on it. */
    val hasPhoto: StateFlow<Boolean> = combine(com.cirava.app.data.people.PersonPhotos.photos, identity.sessionState) { photos, s ->
        (s as? SessionState.Authenticated)?.session?.accountId?.value?.let { photos.containsKey(it) } ?: false
    }.stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.WhileSubscribed(5_000), false)

    fun setOwnPhoto(jpeg: ByteArray?) {
        viewModelScope.launch {
            mutableMessage.value = if (jpeg == null) res(R.string.people_photo_unreadable)
            else directory.setOwnPhoto(jpeg) ?: res(R.string.people_photo_saved)
        }
    }

    fun removeOwnPhoto() {
        viewModelScope.launch { mutableMessage.value = directory.removeOwnPhoto() ?: res(R.string.people_photo_removed) }
    }

    fun setOwnName(name: String?) {
        viewModelScope.launch {
            mutableMessage.value = directory.setOwnName(name) ?: if (name.isNullOrBlank()) res(R.string.people_vm_name_removed) else res(R.string.people_vm_name_saved)
        }
    }

    fun consumeMessage() { mutableMessage.value = null }
}
