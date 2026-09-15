package com.cirava.app.di

import com.cirava.app.data.identity.KeystoreCredentialStore
import com.cirava.app.data.identity.LocalIdentityRepository
import com.cirava.app.data.identity.SecureCredentialStore
import com.cirava.app.domain.identity.IdentityRepository
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.time.Clock
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class IdentityModule {

    @Binds
    abstract fun bindSecureCredentialStore(impl: KeystoreCredentialStore): SecureCredentialStore

    @Binds
    abstract fun bindIdentityRepository(impl: LocalIdentityRepository): IdentityRepository

    companion object {
        /** Injected rather than read statically so tests can pin time. */
        @Provides
        @Singleton
        fun provideClock(): Clock = Clock.systemUTC()

        /** Application-lifetime scope for work that must outlive any one screen. */
        @Provides
        @Singleton
        fun provideApplicationScope(): CoroutineScope =
            CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }
}
