package com.cirava.app.di

import com.cirava.app.data.location.cloud.AndroidDeviceSituationSource
import com.cirava.app.data.location.cloud.BackendEndpoint
import com.cirava.app.data.location.cloud.DeviceSituationSource
import com.cirava.app.data.location.cloud.KtorRemoteLocationApi
import com.cirava.app.data.location.cloud.RemoteLocationApi
import com.cirava.app.data.location.cloud.RemoteLocationRepository
import com.cirava.app.domain.map.MemberLocationSource
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import java.util.Optional
import javax.inject.Singleton

/** The location cloud (docs/adr/0038): one API client when a backend is configured, one cache, one situation source. */
@Module
@InstallIn(SingletonComponent::class)
abstract class LocationCloudModule {

    @Binds
    abstract fun bindDeviceSituationSource(impl: AndroidDeviceSituationSource): DeviceSituationSource

    @Binds
    abstract fun bindSharingSettings(impl: com.cirava.app.data.location.cloud.PrefsLocationSharingSettings): com.cirava.app.data.location.cloud.LocationSharingSettings

    /** The map's member locations now come from the server's answers, still through the presenter's authorization check. */
    /** Who may see whom, from the server: the circle screen reads it rather than the local grant store (2026-11-28). */
    @Binds
    abstract fun bindServerGrantSource(impl: com.cirava.app.data.location.cloud.LocationCloudService): com.cirava.app.data.location.cloud.ServerGrantSource

    @Binds
    abstract fun bindMemberLocationSource(impl: RemoteLocationRepository): MemberLocationSource

    companion object {
        @Provides
        @Singleton
        fun provideRemoteLocationApi(): Optional<RemoteLocationApi> = Optional.ofNullable(BackendAddress.configured()?.let { KtorRemoteLocationApi(it) })

        @Provides
        @Singleton
        fun provideBackendEndpoint(): BackendEndpoint = BackendEndpoint(BackendAddress.configured())
    }
}
