package com.cirava.app.di

import android.os.Build
import com.cirava.app.BuildConfig
import com.cirava.app.data.identity.BackendIdentityRepository
import com.cirava.app.data.identity.DeviceDescriptorProvider
import com.cirava.app.data.identity.DeviceKeyStore
import com.cirava.app.data.identity.IdentityApi
import com.cirava.app.data.identity.KeystoreCredentialStore
import com.cirava.app.data.identity.KeystoreDeviceKeyStore
import com.cirava.app.data.identity.KtorIdentityApi
import com.cirava.app.data.identity.SecureCredentialStore
import com.cirava.app.domain.identity.AccountRepository
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.contract.v1.DeviceDescriptor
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
    abstract fun bindDeviceKeyStore(impl: KeystoreDeviceKeyStore): DeviceKeyStore

    @Binds
    abstract fun bindIdentityRepository(impl: BackendIdentityRepository): IdentityRepository

    @Binds
    abstract fun bindAccountRepository(impl: BackendIdentityRepository): AccountRepository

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

        @Provides
        @Singleton
        fun provideDeviceDescriptorProvider(): DeviceDescriptorProvider = object : DeviceDescriptorProvider {
            override fun describe(deviceId: String) = DeviceDescriptor(
                deviceId = deviceId,
                name = listOf(Build.MANUFACTURER, Build.MODEL).filter { !it.isNullOrBlank() }.joinToString(" ").take(64),
                platform = "android",
                appVersion = BuildConfig.VERSION_NAME.take(32)
            )
        }
    }
}

/**
 * The backend binding exists only when `CIRAVA_BACKEND_BASE_URL` was set in the
 * developer's local.properties (debug) or the release configuration. A release build
 * refuses a plain-HTTP address at construction: cleartext is a local-network affordance.
 */
@Module
@InstallIn(SingletonComponent::class)
object BackendModule {
    @Provides
    @Singleton
    fun provideIdentityApi(): java.util.Optional<IdentityApi> =
        java.util.Optional.ofNullable(BackendAddress.configured()?.let { KtorIdentityApi(it) })
}

/** The one place the backend address is read, so every client obeys the same rule. */
object BackendAddress {
    /**
     * Null when no backend is configured. A release build is given only an https:// address (the build
     * refuses anything else); should one ever carry another, it has no backend rather than a crash at
     * launch — the screens then say so.
     */
    fun configured(): String? {
        val url = BuildConfig.BACKEND_BASE_URL.trim()
        if (url.isEmpty()) return null
        if (!BuildConfig.CLEARTEXT_BACKEND_ALLOWED && !url.startsWith("https://")) return null
        return url
    }
}
