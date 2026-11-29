package com.cirava.app.data.people

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The profile photos this person may see (2026-11-29), keyed by account id: exactly the people the server lists in
 * `/v1/people`, the same people who may see the name. Kept in memory only and cleared at sign-out, like
 * [com.cirava.app.domain.identity.PersonNames]; every avatar reads it, so a photo appears everywhere at once.
 */
object PersonPhotos {
    class Photo(val version: Long, val jpeg: ByteArray)

    private val state = MutableStateFlow<Map<String, Photo>>(emptyMap())
    val photos: StateFlow<Map<String, Photo>> = state.asStateFlow()

    internal fun publish(photos: Map<String, Photo>) { state.value = photos }
    fun clear() { state.value = emptyMap() }
}
