package com.cirava.app.di

import com.cirava.app.data.identity.SessionAccess
import com.cirava.app.data.planner.BackendPlannerGateway
import com.cirava.app.domain.planner.PlannerGateway
import com.cirava.app.domain.planner.UnavailablePlannerGateway
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * The planner's one boundary (docs/adr/0044).
 *
 * It is bound to the backend only where an address exists, because the planner is *shared*:
 * a gathering the family cannot see is not a gathering, and a device-local imitation would
 * let the app claim something it had not done. Anywhere else the honest binding reports
 * that the service is unavailable and the screens say so.
 */
@Module
@InstallIn(SingletonComponent::class)
object PlannerModule {

    @Provides
    @Singleton
    fun providePlannerGateway(session: SessionAccess): PlannerGateway =
        BackendAddress.configured()?.let { BackendPlannerGateway(it, session) } ?: UnavailablePlannerGateway
}
