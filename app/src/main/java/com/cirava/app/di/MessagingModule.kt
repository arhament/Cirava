package com.cirava.app.di

import com.cirava.app.data.messaging.KeystoreMessagingRepository
import com.cirava.app.domain.messaging.MessagePolicy
import com.cirava.app.domain.messaging.MessagingRepository
import com.cirava.app.domain.messaging.MessagingRetentionPolicy
import com.cirava.app.domain.messaging.MessagingSyncGateway
import com.cirava.app.domain.messaging.RemoteMessagingDelivery
import com.cirava.app.domain.messaging.RetryPolicy
import dagger.Binds
import dagger.BindsOptionalOf
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

@Module
@InstallIn(SingletonComponent::class)
abstract class MessagingModule {

    /** Local, encrypted, owner-bound. */
    @Binds
    abstract fun bindMessagingRepository(impl: KeystoreMessagingRepository): MessagingRepository

    /**
     * Declared optional and left empty: there is no backend, so no gateway and no push
     * exist on this build. The service reads `Optional.empty()` and every send stays
     * "Waiting to send" (docs/adr/0030). A deterministic double is bound only in tests.
     */
    @BindsOptionalOf
    abstract fun optionalSyncGateway(): MessagingSyncGateway

    @BindsOptionalOf
    abstract fun optionalRemoteDelivery(): RemoteMessagingDelivery

    companion object {
        @Provides
        fun provideMessagePolicy(): MessagePolicy = MessagePolicy.InitialDefaults

        @Provides
        fun provideRetryPolicy(): RetryPolicy = RetryPolicy.InitialDefaults

        @Provides
        fun provideMessagingRetention(): MessagingRetentionPolicy = MessagingRetentionPolicy.InitialDefaults
    }
}
