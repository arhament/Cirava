package com.cirava.app.di

import com.cirava.app.data.identity.SessionAccess
import com.cirava.app.data.people.BackendPeopleGateway
import com.cirava.app.data.people.PeopleDirectory
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object PeopleModule {

    /** Display names come from the server (docs/adr/0053); with no backend, people keep their short ids. */
    @Provides
    @Singleton
    fun providePeopleDirectory(session: SessionAccess): PeopleDirectory =
        PeopleDirectory(BackendAddress.configured()?.let { BackendPeopleGateway(it, session) })
}
