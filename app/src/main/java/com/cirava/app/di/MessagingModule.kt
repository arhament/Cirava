package com.cirava.app.di

import com.cirava.app.data.identity.SessionAccess
import com.cirava.app.data.messaging.BackendMessagingSyncGateway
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
import java.util.Optional
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class MessagingModule {

    /** Local, encrypted, owner-bound. */
    @Binds
    abstract fun bindMessagingRepository(impl: KeystoreMessagingRepository): MessagingRepository

    /**
     * Still declared optional, and now filled in where an address exists (docs/adr/0045).
     *
     * The old note here said "there is no backend", which stopped being true in Phase 11 and was
     * left uncorrected through four phases — a comment that describes the build it was written for
     * rather than the one it is in. On a build with no backend address the binding is still empty,
     * the service reads `Optional.empty()` and every send honestly stays "Waiting to send"
     * (docs/adr/0030). Push is bound in checkpoint D.
     */
    @BindsOptionalOf
    abstract fun optionalRemoteDelivery(): RemoteMessagingDelivery

    companion object {
        /**
         * The real gateway wherever a backend address is configured, and nothing at all otherwise.
         *
         * Returning null rather than a local imitation is the whole point: a device-local stand-in
         * would let the app claim a message had been carried to somebody when nothing had left the
         * phone, which is the one thing a messaging product must never do.
         */
        @Provides
        @Singleton
        fun provideMessagingSyncGateway(session: SessionAccess): Optional<MessagingSyncGateway> =
            Optional.ofNullable(BackendAddress.configured()?.let { BackendMessagingSyncGateway(it, session) })

        @Provides
        fun provideMessagePolicy(): MessagePolicy = MessagePolicy.InitialDefaults

        @Provides
        fun provideRetryPolicy(): RetryPolicy = RetryPolicy.InitialDefaults

        @Provides
        fun provideMessagingRetention(): MessagingRetentionPolicy = MessagingRetentionPolicy.InitialDefaults
    }
}
