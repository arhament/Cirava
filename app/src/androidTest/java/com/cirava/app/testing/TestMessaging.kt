package com.cirava.app.testing

import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.messaging.MessagePolicy
import com.cirava.app.domain.messaging.MessagingRepository
import com.cirava.app.domain.messaging.MessagingSyncGateway
import com.cirava.app.domain.messaging.RetryPolicy
import com.cirava.app.domain.messaging.service.MessagingService
import com.cirava.app.features.messaging.MessagingViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.time.Clock
import java.util.Optional

/**
 * The messaging stack on hardware: the real service and ViewModel over an in-memory
 * store (the Keystore-backed store has its own test), so a run never leaves a
 * conversation behind on the phone. No gateway is bound unless a test passes the
 * deterministic double — exactly as the app has none.
 */
object TestMessaging {

    class Stack(
        val repository: MessagingRepository,
        val service: MessagingService,
        val viewModel: MessagingViewModel
    )

    fun stack(
        identity: IdentityRepository,
        clock: Clock,
        circles: TestCircles.Stack,
        repository: MessagingRepository = MemoryMessagingRepository(),
        gateway: MessagingSyncGateway? = null
    ): Stack {
        val service = MessagingService(
            repository, circles.repository, identity, Optional.ofNullable(gateway), Optional.empty(),
            MessagePolicy.InitialDefaults, RetryPolicy.InitialDefaults, clock, CoroutineScope(SupervisorJob() + Dispatchers.Default)
        ).also { it.start() }
        return Stack(repository, service, MessagingViewModel(identity, repository, service, circles.repository, clock))
    }
}
