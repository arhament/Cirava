package com.cirava.app.di

import com.cirava.app.data.map.ManifestMapConfiguration
import com.cirava.app.data.place.KeystorePlaceRepository
import com.cirava.app.data.place.search.GooglePlacesDataSource
import com.cirava.app.domain.map.MapAvailability
import com.cirava.app.domain.map.MapConfiguration
import com.cirava.app.domain.place.PlaceRepository
import com.cirava.app.domain.place.search.PlaceSearchDataSource
import com.cirava.app.domain.place.search.UnavailablePlaceSearchDataSource
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Provider
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class MapModule {
    /** Short addresses for people not at a saved place: Android's own geocoder, on the viewer's phone (2026-11-29). */
    @Binds
    abstract fun bindAddressResolver(impl: com.cirava.app.data.place.address.AndroidGeocoderAddresses): com.cirava.app.data.place.address.AddressResolver


    /** Encrypted, device-bound place storage. See KeystorePlaceRepository and ADR 0015. */
    @Binds
    abstract fun bindPlaceRepository(impl: KeystorePlaceRepository): PlaceRepository

    @Binds
    abstract fun bindMapConfiguration(impl: ManifestMapConfiguration): MapConfiguration

    companion object {
        /**
         * The Google adapter only on a build with a key (docs/adr/0042); otherwise the
         * unavailable source, which says so and sends nothing. Decided once per process.
         */
        @Provides
        @Singleton
        fun providePlaceSearchDataSource(configuration: ManifestMapConfiguration, google: Provider<GooglePlacesDataSource>): PlaceSearchDataSource =
            if (configuration.availability() == MapAvailability.Available) google.get() else UnavailablePlaceSearchDataSource
    }
}
