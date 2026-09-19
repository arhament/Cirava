package com.cirava.app.di

import com.cirava.app.BuildConfig
import com.cirava.app.data.circle.BackendCircleCommands
import com.cirava.app.data.circle.CachedCircleRepository
import com.cirava.app.data.circle.CircleApi
import com.cirava.app.data.circle.CircleSync
import com.cirava.app.data.circle.CircleSyncSource
import com.cirava.app.data.circle.KtorCircleApi
import com.cirava.app.data.identity.SessionAccess
import com.cirava.app.data.identity.BackendIdentityRepository
import com.cirava.app.domain.circle.CircleCommands
import com.cirava.app.domain.circle.CircleRepository
import com.cirava.app.domain.circle.service.LocalCircleCommands
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import java.time.Clock
import java.util.Optional
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class CircleModule {

    /** The persisted cache every feature reads; with a backend it holds what the server last said (docs/adr/0034). */
    @Binds
    abstract fun bindCircleRepository(impl: CachedCircleRepository): CircleRepository

    @Binds
    abstract fun bindSessionAccess(impl: BackendIdentityRepository): SessionAccess

    @Binds
    abstract fun bindCircleSyncSource(impl: CircleSync): CircleSyncSource

    companion object {
        /** Present only when a backend address is configured on this build. */
        @Provides
        @Singleton
        fun provideCircleApi(): Optional<CircleApi> {
            val url = BuildConfig.BACKEND_BASE_URL.trim()
            return if (url.isEmpty()) Optional.empty() else Optional.of(KtorCircleApi(url))
        }

        /** Server commands when there is a server; the Phase 4 local services otherwise. The screens cannot tell. */
        @Provides
        @Singleton
        fun provideCircleCommands(api: Optional<CircleApi>, session: SessionAccess, cache: CachedCircleRepository, clock: Clock, local: LocalCircleCommands): CircleCommands =
            api.map<CircleCommands> { BackendCircleCommands(it, session, cache, clock) }.orElse(local)
    }
}
