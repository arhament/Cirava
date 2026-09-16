package com.cirava.app.di

import com.cirava.app.data.safety.KeystoreSafetyRepository
import com.cirava.app.data.safety.SharedPreferencesSafetyPreferencesStore
import com.cirava.app.domain.safety.SafetyPreferencesStore
import com.cirava.app.domain.safety.SafetyRepository
import com.cirava.app.domain.safety.SafetyRetentionPolicy
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

@Module
@InstallIn(SingletonComponent::class)
abstract class SafetyModule {

    /** Local, encrypted, this phone only. `SafetySyncGateway` has no binding: there is no backend (docs/adr/0021). */
    @Binds
    abstract fun bindSafetyRepository(impl: KeystoreSafetyRepository): SafetyRepository

    @Binds
    abstract fun bindSafetyPreferencesStore(impl: SharedPreferencesSafetyPreferencesStore): SafetyPreferencesStore

    companion object {
        @Provides
        fun provideRetentionPolicy(): SafetyRetentionPolicy = SafetyRetentionPolicy.InitialDefaults
    }
}
