package com.cirava.app.features.circles

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * An invitation link the activity received (`cirava://join/<token>`), held until the
 * navigation host can show the join screen. Kept out of navigation arguments so the
 * token never appears in a route, a log line or a saved instance state.
 */
@Singleton
class PendingJoinStore @Inject constructor() {
    private val mutable = MutableStateFlow<String?>(null)
    val pending: StateFlow<String?> = mutable.asStateFlow()
    fun offer(link: String?) { mutable.value = link }
    fun consume() { mutable.value = null }
}
