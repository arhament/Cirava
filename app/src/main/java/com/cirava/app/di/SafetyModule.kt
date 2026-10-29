package com.cirava.app.di

import com.cirava.app.data.identity.SessionAccess
import com.cirava.app.data.safety.BackendSafetySyncGateway
import com.cirava.app.data.safety.KeystoreSafetyRepository
import com.cirava.app.data.safety.SharedPreferencesSafetyPreferencesStore
import com.cirava.app.domain.safety.SafetyPreferencesStore
import com.cirava.app.domain.safety.SafetyRepository
import com.cirava.app.domain.safety.SafetyRetentionPolicy
import com.cirava.app.domain.safety.SafetySyncGateway
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import java.util.Optional
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class SafetyModule {

    /** Local, encrypted, and still the record the person's own phone keeps. */
    @Binds
    abstract fun bindSafetyRepository(impl: KeystoreSafetyRepository): SafetyRepository

    /** Which emergency-contact alerts were already announced on this phone: ids only (R9). */
    @Binds
    abstract fun bindAnnouncedContactAlerts(impl: com.cirava.app.data.safety.SharedPreferencesAnnouncedContactAlerts): com.cirava.app.data.safety.AnnouncedContactAlerts

    @Binds
    abstract fun bindSafetyPreferencesStore(impl: SharedPreferencesSafetyPreferencesStore): SafetyPreferencesStore

    companion object {
        @Provides
        fun provideRetentionPolicy(): SafetyRetentionPolicy = SafetyRetentionPolicy.InitialDefaults

        /**
         * The server, where one exists (docs/adr/0045). ADR 0021 said this had no binding because
         * there was no backend; there has been one since Phase 11, and safety was the last boundary
         * still waiting.
         *
         * Empty on a build with no address, and then every audience delivery honestly reads
         * `AwaitingRemoteCapability`: a local stand-in would let the app tell somebody their family
         * had been alerted when nothing had left the phone.
         */
        @Provides
        @Singleton
        fun provideSafetySyncGateway(session: SessionAccess): Optional<SafetySyncGateway> =
            Optional.ofNullable(BackendAddress.configured()?.let { BackendSafetySyncGateway(it, session) })

        /** Emergency contacts live on the server only; with no backend there are none to manage, and the screen says so. */
        @Provides
        @Singleton
        fun provideEmergencyContactsGateway(session: SessionAccess): Optional<com.cirava.app.domain.safety.EmergencyContactsGateway> =
            Optional.ofNullable(BackendAddress.configured()?.let { com.cirava.app.data.safety.BackendEmergencyContactsGateway(it, session) })
    }
}
