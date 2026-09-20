package com.cirava.app.di

import com.cirava.app.BuildConfig
import com.cirava.app.data.push.FirebaseTokenSource
import com.cirava.app.data.push.KtorPushApi
import com.cirava.app.data.push.PushApi
import com.cirava.app.data.push.PushGateway
import com.cirava.app.data.push.PushTokenSource
import com.cirava.app.domain.notification.RemotePushDelivery
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import java.util.Optional
import javax.inject.Singleton

/** Push (docs/adr/0036): one gateway, honest about what this build can do. */
@Module
@InstallIn(SingletonComponent::class)
abstract class PushModule {

    @Binds
    abstract fun bindRemotePushDelivery(impl: PushGateway): RemotePushDelivery

    /** Firebase is only touched when the build carries its settings; the source says so otherwise. */
    @Binds
    abstract fun bindPushTokenSource(impl: FirebaseTokenSource): PushTokenSource

    companion object {
        /** Present only when a backend address is configured on this build. */
        @Provides
        @Singleton
        fun providePushApi(): Optional<PushApi> {
            val url = BuildConfig.BACKEND_BASE_URL.trim()
            return if (url.isEmpty()) Optional.empty() else Optional.of(KtorPushApi(url))
        }
    }
}
