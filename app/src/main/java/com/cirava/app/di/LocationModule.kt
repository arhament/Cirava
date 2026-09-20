package com.cirava.app.di

import com.cirava.app.data.location.AndroidLocationDataSource
import com.cirava.app.data.location.DeviceLocationRepository
import com.cirava.app.data.location.LocalLocationShareRepository
import com.cirava.app.domain.location.FreshnessPolicy
import com.cirava.app.domain.location.LocationDataSource
import com.cirava.app.domain.location.LocationRepository
import com.cirava.app.domain.location.SamplingPolicy
import com.cirava.app.domain.location.TimestampPolicy
import com.cirava.app.domain.location.share.LocationShareRepository
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

@Module
@InstallIn(SingletonComponent::class)
abstract class LocationModule {

    /** Fused when Play services are usable, the platform client otherwise; the engine never knows which (docs/adr/0037). */
    @Binds
    abstract fun bindLocationDataSource(impl: com.cirava.app.data.location.LocationProviderSelector): LocationDataSource

    @Binds
    abstract fun bindLocationRepository(impl: DeviceLocationRepository): LocationRepository

    /** Local in-memory storage until a backend exists. See LocalLocationShareRepository. */
    @Binds
    abstract fun bindLocationShareRepository(impl: LocalLocationShareRepository): LocationShareRepository

    companion object {
        // All three are INITIAL DEFAULTS pending telemetry. Provided here, not read as
        // constants, so re-deriving them is a change in one place.
        @Provides
        fun provideFreshnessPolicy(): FreshnessPolicy = FreshnessPolicy.InitialDefaults

        @Provides
        fun provideSamplingPolicy(): SamplingPolicy = SamplingPolicy.InitialDefaults

        @Provides
        fun provideTimestampPolicy(): TimestampPolicy = TimestampPolicy.InitialDefaults
    }
}
