package com.cirava.app.di

import com.cirava.app.data.driving.AndroidDeviceInteractionSource
import com.cirava.app.data.driving.KeystoreDrivingRepository
import com.cirava.app.domain.driving.DeviceInteractionSource
import com.cirava.app.domain.driving.DrivingAbandonPolicy
import com.cirava.app.domain.driving.DrivingEvidencePolicy
import com.cirava.app.domain.driving.DrivingRepository
import com.cirava.app.domain.driving.DrivingRetentionPolicy
import com.cirava.app.domain.driving.MovementPolicy
import com.cirava.app.domain.location.FreshnessPolicy
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

@Module
@InstallIn(SingletonComponent::class)
abstract class DrivingModule {

    /** Local, encrypted, this phone only. `DrivingSyncGateway` has no binding: there is no backend (docs/adr/0024). */
    @Binds
    abstract fun bindDrivingRepository(impl: KeystoreDrivingRepository): DrivingRepository

    /** The only screen listener; registered exactly while a session is observed (docs/adr/0026). */
    @Binds
    abstract fun bindInteractionSource(impl: AndroidDeviceInteractionSource): DeviceInteractionSource

    companion object {
        @Provides
        fun provideMovementPolicy(): MovementPolicy = MovementPolicy.InitialDefaults

        /** The same freshness thresholds the location screen uses: one truth model, not two. */
        @Provides
        fun provideEvidencePolicy(freshness: FreshnessPolicy): DrivingEvidencePolicy = DrivingEvidencePolicy(freshness = freshness)

        @Provides
        fun provideAbandonPolicy(): DrivingAbandonPolicy = DrivingAbandonPolicy.InitialDefaults

        @Provides
        fun provideRetentionPolicy(): DrivingRetentionPolicy = DrivingRetentionPolicy.InitialDefaults

        /** Driving mode shared across phones; absent on a build with no backend, and the screens say so. */
        @Provides
        @javax.inject.Singleton
        fun provideDrivingPresenceGateway(session: com.cirava.app.data.identity.SessionAccess): java.util.Optional<com.cirava.app.domain.driving.DrivingPresenceGateway> =
            java.util.Optional.ofNullable(BackendAddress.configured()?.let { com.cirava.app.data.driving.BackendDrivingPresenceGateway(it, session) })
    }
}
