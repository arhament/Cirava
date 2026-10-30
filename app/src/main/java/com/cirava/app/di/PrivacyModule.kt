package com.cirava.app.di

import com.cirava.app.data.identity.SessionAccess
import com.cirava.app.data.privacy.BackendPrivacyGateway
import com.cirava.app.data.privacy.PrivacyGateway
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import java.util.Optional
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object PrivacyModule {

    /** The person's data rights live on the server (docs/adr/0051); with no backend the screen says nothing is kept there. */
    @Provides
    @Singleton
    fun providePrivacyGateway(session: SessionAccess): Optional<PrivacyGateway> =
        Optional.ofNullable(BackendAddress.configured()?.let { BackendPrivacyGateway(it, session) })
}
