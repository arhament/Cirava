package com.cirava.app.di

import android.content.Context
import com.cirava.app.data.billing.BackendBillingGateway
import com.cirava.app.data.billing.BillingGateway
import com.cirava.app.data.billing.PlayBillingStore
import com.cirava.app.data.billing.PlayStore
import com.cirava.app.data.identity.SessionAccess
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.util.Optional
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object BillingModule {

    /** Membership is decided by the server (docs/adr/0052); with no backend the screen says it isn't available. */
    @Provides
    @Singleton
    fun provideBillingGateway(session: SessionAccess): Optional<BillingGateway> =
        Optional.ofNullable(BackendAddress.configured()?.let { BackendBillingGateway(it, session) })

    /** Google Play on this phone. Connects lazily, only when the Membership screen asks. */
    @Provides
    @Singleton
    fun providePlayStore(@ApplicationContext context: Context): PlayStore = PlayBillingStore(context)
}
