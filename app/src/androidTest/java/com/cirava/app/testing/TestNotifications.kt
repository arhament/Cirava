package com.cirava.app.testing

import android.content.Context
import com.cirava.app.data.notification.AndroidNotificationDelivery
import com.cirava.app.domain.circle.service.CircleAuthorization
import com.cirava.app.domain.event.CircleEventAdapter
import com.cirava.app.domain.event.DrivingEventAdapter
import com.cirava.app.domain.event.MessagingEventAdapter
import com.cirava.app.domain.event.SafetyEventAdapter
import com.cirava.app.data.driving.AndroidDeviceInteractionSource
import com.cirava.app.domain.driving.DrivingAbandonPolicy
import com.cirava.app.domain.driving.DrivingEvidencePolicy
import com.cirava.app.domain.driving.MovementPolicy
import com.cirava.app.domain.driving.service.DrivingService
import com.cirava.app.domain.location.FreshnessPolicy
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.notification.AppForegroundState
import com.cirava.app.domain.notification.NotificationDelivery
import com.cirava.app.domain.notification.NotificationPreferences
import com.cirava.app.domain.notification.NotificationPreferencesStore
import com.cirava.app.domain.notification.NotificationService
import com.cirava.app.domain.notification.NotificationTargetResolver
import com.cirava.app.domain.notification.ZoneSource
import com.cirava.app.domain.safety.SafetyRepository
import com.cirava.app.features.notifications.NotificationsViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.Clock
import java.time.ZoneId

/**
 * The real notification stack on real hardware: the Android delivery, the service,
 * the resolver and the ViewModel. Preferences live in memory so a test never leaves a
 * setting behind; the foreground flag is the test's to set.
 */
object TestNotifications {

    class MemoryPreferences(initial: NotificationPreferences = NotificationPreferences.Default) : NotificationPreferencesStore {
        private val state = MutableStateFlow(initial)
        override val preferences: StateFlow<NotificationPreferences> = state.asStateFlow()
        override fun update(transform: (NotificationPreferences) -> NotificationPreferences) { state.value = transform(state.value) }
    }

    class Stack(
        val delivery: NotificationDelivery,
        val preferences: MemoryPreferences,
        val foreground: AppForegroundState,
        val service: NotificationService,
        val viewModel: NotificationsViewModel
    )

    fun stack(
        context: Context,
        identity: IdentityRepository,
        clock: Clock,
        circles: TestCircles.Stack,
        foreground: AppForegroundState = AppForegroundState(),
        preferences: MemoryPreferences = MemoryPreferences(),
        delivery: NotificationDelivery = AndroidNotificationDelivery(context.applicationContext),
        safety: SafetyRepository = TestSafety.MemoryRepository(),
        driving: TestDriving.Stack? = null,
        messaging: TestMessaging.Stack? = null
    ): Stack {
        val messagingStack = messaging ?: TestMessaging.stack(identity, clock, circles)
        val drivingRepository = driving?.repository ?: TestDriving.MemoryRepository()
        val drivingService = driving?.service ?: DrivingService(
            drivingRepository, circles.repository, TestDriving.FakeLocation(), AndroidDeviceInteractionSource(context.applicationContext), foreground,
            FreshnessPolicy.InitialDefaults, MovementPolicy.InitialDefaults, DrivingEvidencePolicy.InitialDefaults, DrivingAbandonPolicy.InitialDefaults,
            clock, CoroutineScope(SupervisorJob() + Dispatchers.Default)
        )
        val service = NotificationService(
            identity = identity,
            circles = circles.repository,
            adapter = CircleEventAdapter(circles.repository),
            safety = safety,
            safetyAdapter = SafetyEventAdapter(circles.repository),
            driving = drivingRepository,
            drivingAdapter = DrivingEventAdapter(drivingService),
            messaging = messagingStack.repository,
            messagingAdapter = MessagingEventAdapter(messagingStack.service),
            messagingService = messagingStack.service,
            preferences = preferences,
            delivery = delivery,
            foreground = foreground,
            clock = clock,
            zone = ZoneSource { ZoneId.systemDefault() },
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        )
        service.start()
        val resolver = NotificationTargetResolver(identity, CircleAuthorization(circles.repository, clock), safety, messagingStack.service)
        return Stack(delivery, preferences, foreground, service, NotificationsViewModel(preferences, delivery, service, resolver))
    }
}
