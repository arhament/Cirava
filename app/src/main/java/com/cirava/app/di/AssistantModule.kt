package com.cirava.app.di

import com.cirava.app.data.assistant.BackendAssistantGateway
import com.cirava.app.data.identity.SessionAccess
import com.cirava.app.domain.assistant.AssistantGateway
import com.cirava.app.domain.assistant.PersonLabels
import com.cirava.app.domain.messaging.service.MessagingService
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import java.util.Optional
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object AssistantModule {

    /** The assistant lives on the server (docs/adr/0049); with no backend there is none, and the screen says so. */
    @Provides
    @Singleton
    fun provideAssistantGateway(session: SessionAccess): Optional<AssistantGateway> =
        Optional.ofNullable(BackendAddress.configured()?.let { BackendAssistantGateway(it, session) })

    /** The labels the person set in messaging — this phone's only names for people until accounts have names (R11). */
    @Provides
    fun providePersonLabels(messaging: MessagingService): PersonLabels =
        PersonLabels { me -> messaging.conversationsFor(me).labels.mapValues { it.value.label } }
}
