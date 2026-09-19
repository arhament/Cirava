package com.cirava.app.data.circle

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** What the circle screens need to know about freshness, and the one way to ask for more. */
interface CircleSyncSource {
    val state: StateFlow<CircleSyncState>
    suspend fun refresh(): Boolean

    /** No backend: the local store is all there is, and the screen says so. */
    object None : CircleSyncSource {
        override val state: StateFlow<CircleSyncState> = MutableStateFlow(CircleSyncState.LocalOnly)
        override suspend fun refresh(): Boolean = false
    }
}
