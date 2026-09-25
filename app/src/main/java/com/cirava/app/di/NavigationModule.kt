package com.cirava.app.di

import com.cirava.app.data.identity.SessionAccess

import com.cirava.app.data.map.ManifestMapConfiguration
import com.cirava.app.data.navigation.BackendRoutePlanningGateway
import com.cirava.app.data.navigation.BackendTripSharingGateway
import com.cirava.app.data.navigation.GoogleNavigationBoundary
import com.cirava.app.domain.map.MapAvailability
import com.cirava.app.domain.navigation.NavigationBoundary
import com.cirava.app.domain.navigation.RoutePlanningGateway
import com.cirava.app.domain.navigation.TripSharingGateway
import com.cirava.app.domain.navigation.UnavailableNavigationBoundary
import com.cirava.app.domain.navigation.UnavailableRoutePlanningGateway
import com.cirava.app.domain.navigation.UnavailableTripSharingGateway
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Provider
import javax.inject.Singleton

/**
 * The two navigation boundaries, each bound to the real thing only where it can work
 * (docs/adr/0043).
 *
 * Route planning goes through Cirava's backend, so it exists only where a backend address
 * does — the app holds no routing credential, because a Routes API key cannot be
 * restricted to an Android app. Guidance comes from the Navigation SDK, so it exists only
 * where the build has an Android key. Anywhere else, the honest bindings report that and
 * start nothing, and the screens say so rather than showing something fake.
 */
@Module
@InstallIn(SingletonComponent::class)
object NavigationModule {

    @Provides
    @Singleton
    fun provideRoutePlanningGateway(session: SessionAccess): RoutePlanningGateway =
        BackendAddress.configured()?.let { BackendRoutePlanningGateway(it, session) } ?: UnavailableRoutePlanningGateway

    /**
     * Trip sharing lives on the same backend, for the same reason: the people a trip is shared
     * with are decided by rows on a server, not by a client that could be talked out of it.
     */
    @Provides
    @Singleton
    fun provideTripSharingGateway(session: SessionAccess): TripSharingGateway =
        BackendAddress.configured()?.let { BackendTripSharingGateway(it, session) } ?: UnavailableTripSharingGateway

    @Provides
    @Singleton
    fun provideNavigationBoundary(
        configuration: ManifestMapConfiguration,
        google: Provider<GoogleNavigationBoundary>
    ): NavigationBoundary =
        if (configuration.availability() == MapAvailability.Available) google.get() else UnavailableNavigationBoundary
}
