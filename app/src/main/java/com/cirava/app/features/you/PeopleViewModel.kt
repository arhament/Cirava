package com.cirava.app.features.you

import com.cirava.app.core.text.UiText
import com.cirava.app.core.text.res
import com.cirava.app.R
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cirava.app.data.people.PeopleDirectory
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.SessionState
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Keeps [com.cirava.app.domain.identity.PersonNames] filled while someone is signed in, and edits
 * this person's own display name (docs/adr/0053).
 */
@HiltViewModel
class PeopleViewModel @Inject constructor(
    private val directory: PeopleDirectory,
    identity: IdentityRepository
) : ViewModel() {
    val ownName: StateFlow<String?> = directory.ownName
    val editable: Boolean get() = directory.available

    private val mutableMessage = MutableStateFlow<UiText?>(null)
    val message: StateFlow<UiText?> = mutableMessage.asStateFlow()

    init {
        viewModelScope.launch {
            identity.sessionState.map { it is SessionState.Authenticated }.distinctUntilChanged().collect { signedIn ->
                if (signedIn) directory.refresh() else directory.clear()
            }
        }
    }

    /** Circles changed: who may be seen may have changed too. */
    fun refresh() { viewModelScope.launch { directory.refresh() } }

    fun setOwnName(name: String?) {
        viewModelScope.launch {
            mutableMessage.value = directory.setOwnName(name) ?: if (name.isNullOrBlank()) res(R.string.people_vm_name_removed) else res(R.string.people_vm_name_saved)
        }
    }

    fun consumeMessage() { mutableMessage.value = null }
}
