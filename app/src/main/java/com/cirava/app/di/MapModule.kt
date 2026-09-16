package com.cirava.app.di

import com.cirava.app.data.map.ManifestMapConfiguration
import com.cirava.app.data.place.KeystorePlaceRepository
import com.cirava.app.domain.map.MapConfiguration
import com.cirava.app.domain.map.MemberLocationSource
import com.cirava.app.domain.map.NoMemberLocations
import com.cirava.app.domain.place.PlaceRepository
import com.cirava.app.domain.place.search.PlaceSearchDataSource
import com.cirava.app.domain.place.search.UnavailablePlaceSearchDataSource
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

@Module
@InstallIn(SingletonComponent::class)
abstract class MapModule {

    /** Encrypted, device-bound place storage. See KeystorePlaceRepository and ADR 0015. */
    @Binds
    abstract fun bindPlaceRepository(impl: KeystorePlaceRepository): PlaceRepository

    @Binds
    abstract fun bindMapConfiguration(impl: ManifestMapConfiguration): MapConfiguration

    companion object {
        /** No provider in this phase (ADR 0014). The search surface says so; nothing leaves the device. */
        @Provides
        fun providePlaceSearchDataSource(): PlaceSearchDataSource = UnavailablePlaceSearchDataSource

        /** REQUIRES BACKEND. See MemberLocationSource. */
        @Provides
        fun provideMemberLocationSource(): MemberLocationSource = NoMemberLocations
    }
}
