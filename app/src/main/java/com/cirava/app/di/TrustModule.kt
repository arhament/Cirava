package com.cirava.app.di

import com.cirava.app.data.identity.SessionAccess
import com.cirava.app.data.location.cloud.LocationCloudService
import com.cirava.app.data.people.PeopleDirectory
import com.cirava.app.data.trust.BackendBlockGateway
import com.cirava.app.data.trust.BackendReportGateway
import com.cirava.app.data.trust.BlockDirectory
import com.cirava.app.data.trust.BlockGateway
import com.cirava.app.data.trust.ReportGateway
import com.cirava.app.data.trust.BackendTermsGateway
import com.cirava.app.data.trust.TermsDirectory
import com.cirava.app.data.trust.TermsGateway
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Provider
import javax.inject.Singleton

/** Reporting and blocking (2026-11-29); with no backend each says so instead of pretending. */
@Module
@InstallIn(SingletonComponent::class)
object TrustModule {
    @Provides
    @Singleton
    fun provideReportGateway(session: SessionAccess): ReportGateway =
        BackendAddress.configured()?.let { BackendReportGateway(it, session) } ?: ReportGateway.None

    @Provides
    @Singleton
    fun provideBlockGateway(session: SessionAccess): BlockGateway =
        BackendAddress.configured()?.let { BackendBlockGateway(it, session) } ?: BlockGateway.None

    /** Terms of use (2026-11-29). */
    @Provides
    @Singleton
    fun provideTermsGateway(session: SessionAccess): TermsGateway =
        BackendAddress.configured()?.let { BackendTermsGateway(it, session) } ?: TermsGateway.None

    @Provides
    @Singleton
    fun provideTermsDirectory(gateway: TermsGateway): TermsDirectory = TermsDirectory(gateway)

    /** After a block: photos change (the blocked person's view), and the blocker's ended grants leave their list. */
    @Provides
    @Singleton
    fun provideBlockDirectory(gateway: BlockGateway, people: PeopleDirectory, cloud: Provider<LocationCloudService>): BlockDirectory =
        BlockDirectory(gateway) { people.refresh(); cloud.get().refreshVisibility() }
}
