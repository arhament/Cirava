package com.cirava.app.domain.notification

import kotlinx.coroutines.flow.StateFlow

/** Preferences are not secrets; whatever backs this may be plain app-private storage. */
interface NotificationPreferencesStore {
    val preferences: StateFlow<NotificationPreferences>
    fun update(transform: (NotificationPreferences) -> NotificationPreferences)
}
