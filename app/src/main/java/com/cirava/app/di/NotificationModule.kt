package com.cirava.app.di

import com.cirava.app.data.notification.AndroidNotificationDelivery
import com.cirava.app.data.notification.SharedPreferencesNotificationPreferencesStore
import com.cirava.app.domain.notification.NotificationDelivery
import com.cirava.app.domain.notification.NotificationPreferencesStore
import com.cirava.app.domain.notification.ZoneSource
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import java.time.ZoneId

@Module
@InstallIn(SingletonComponent::class)
abstract class NotificationModule {

    /** Local delivery only. Remote push is an interface with no binding — there is no backend (ADR 0016). */
    @Binds
    abstract fun bindNotificationDelivery(impl: AndroidNotificationDelivery): NotificationDelivery

    @Binds
    abstract fun bindPreferencesStore(impl: SharedPreferencesNotificationPreferencesStore): NotificationPreferencesStore

    companion object {
        /** Quiet periods are evaluated in the phone's zone at the moment of decision, never a stored one. */
        @Provides
        fun provideZoneSource(): ZoneSource = ZoneSource { ZoneId.systemDefault() }
    }
}
