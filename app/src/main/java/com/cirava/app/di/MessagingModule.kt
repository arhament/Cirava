package com.cirava.app.di

import com.cirava.app.data.identity.SessionAccess
import com.cirava.app.data.location.cloud.LocationCloudService
import com.cirava.app.data.messaging.BackendMessagingSyncGateway
import com.cirava.app.data.messaging.SocketMessagingDelivery
import com.cirava.app.data.messaging.KeystoreMessagingRepository
import com.cirava.app.domain.messaging.MessagePolicy
import com.cirava.app.domain.messaging.MessagingRepository
import com.cirava.app.domain.messaging.MessagingRetentionPolicy
import com.cirava.app.domain.messaging.MessagingSyncGateway
import com.cirava.app.domain.messaging.RemoteMessagingDelivery
import com.cirava.app.domain.messaging.RetryPolicy
import dagger.Binds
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

    companion object {
        /**
         * The real gateway wherever a backend address is configured, and nothing at all otherwise.
         *
         * Returning null rather than a local imitation is the whole point: a device-local stand-in
         * would let the app claim a message had been carried to somebody when nothing had left the
         * phone, which is the one thing a messaging product must never do.
         */
        /**
         * The real gateway wherever a backend address is configured, and nothing at all otherwise.
         *
         * The old note in this module said "there is no backend", which stopped being true in Phase
         * 11 and was left uncorrected through four phases — a comment describing the build it was
         * written for rather than the one it is in. With no address the binding is still empty, the
         * service reads `Optional.empty()` and every send honestly says it is waiting
         * (docs/adr/0030), because a device-local stand-in would let the app claim a message reached
         * somebody when nothing had left the phone.
         */
        @Provides
        @Singleton
        fun provideMessagingSyncGateway(session: SessionAccess): Optional<MessagingSyncGateway> =
            Optional.ofNullable(BackendAddress.configured()?.let { BackendMessagingSyncGateway(it, session) })

        /**
         * Other people's messages while the app runs, over the socket the location cloud already
         * holds (docs/adr/0045). Bound only together with a gateway, because the frame is a nudge and
         * the gateway is what actually fetches — a delivery with nothing to fetch through would
         * announce changes it could not produce.
         */
        @Provides
        @Singleton
        fun provideRemoteMessagingDelivery(
            cloud: LocationCloudService,
            gateway: Optional<MessagingSyncGateway>,
            repository: MessagingRepository
        ): Optional<RemoteMessagingDelivery> =
            Optional.ofNullable(gateway.orElse(null)?.let { SocketMessagingDelivery(cloud, it, repository) })

        @Provides
        fun provideMessagePolicy(): MessagePolicy = MessagePolicy.InitialDefaults

        @Provides
        fun provideRetryPolicy(): RetryPolicy = RetryPolicy.InitialDefaults

        @Provides
        fun provideMessagingRetention(): MessagingRetentionPolicy = MessagingRetentionPolicy.InitialDefaults
    }
}
