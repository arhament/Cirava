package com.cirava.app.di

import com.cirava.app.data.identity.SessionAccess
import com.cirava.app.data.planner.BackendPlannerGateway
import com.cirava.app.data.planner.KeystorePlannerOutbox
import com.cirava.app.domain.planner.NoPlannerOutbox
import com.cirava.app.domain.planner.PlannerGateway
import com.cirava.app.domain.planner.PlannerOutbox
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

    /**
     * The queue of changes made while out of signal. Encrypted, because it holds the same data
     * the planner does; and bound only where a backend exists, since a queue with nowhere to
     * drain to would collect intent that is never carried out.
     */
    @Provides
    @Singleton
    fun providePlannerOutbox(
        @dagger.hilt.android.qualifiers.ApplicationContext context: android.content.Context
    ): PlannerOutbox =
        if (BackendAddress.configured() != null) KeystorePlannerOutbox(context) else NoPlannerOutbox

    /** Which planner items this phone has already announced, so push, foreground and realtime never repeat one. */
    @Provides
    @Singleton
    fun provideAnnouncedPlannerItems(
        @dagger.hilt.android.qualifiers.ApplicationContext context: android.content.Context
    ): com.cirava.app.data.planner.AnnouncedPlannerItems = com.cirava.app.data.planner.SharedPreferencesAnnouncedPlannerItems(context)
}
