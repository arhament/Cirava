package com.cirava.app.di

import android.content.Context
import com.cirava.app.data.calls.BackendCallsGateway
import com.cirava.app.data.calls.WebRtcCallMedia
import com.cirava.app.data.identity.SessionAccess
import com.cirava.app.data.location.cloud.LocationCloudService
import com.cirava.app.domain.calls.CallController
import com.cirava.app.domain.calls.CallsGateway
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.SessionState
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import java.time.Clock
import java.util.Optional
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object CallsModule {

    /** Calls are placed through the server (docs/adr/0050); with no backend there are none, and no button offers one. */
    @Provides
    @Singleton
    fun provideCallsGateway(session: SessionAccess): Optional<CallsGateway> =
        Optional.ofNullable(BackendAddress.configured()?.let { BackendCallsGateway(it, session) })

    @Provides
    @Singleton
    fun provideCallMediaFactory(@ApplicationContext context: Context): WebRtcCallMedia.Factory = WebRtcCallMedia.Factory(context)

    /** One call at a time per phone, for the life of the process; signals ride the location cloud's socket and push. */
    @Provides
    @Singleton
    fun provideCallController(
        gateway: Optional<CallsGateway>,
        media: WebRtcCallMedia.Factory,
        identity: IdentityRepository,
        cloud: LocationCloudService,
        scope: CoroutineScope,
        clock: Clock
    ): CallController = CallController(
        gateway.orElse(null), media,
        { (identity.sessionState.value as? SessionState.Authenticated)?.session?.accountId?.value },
        cloud.callSignals, scope, clock
    )
}
