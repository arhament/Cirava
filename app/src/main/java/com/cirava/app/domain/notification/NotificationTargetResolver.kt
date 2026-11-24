package com.cirava.app.domain.notification

import com.cirava.app.domain.circle.service.CircleAuthorization
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.messaging.service.MessagingService
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.permission.Action
import com.cirava.app.domain.permission.Resource
import com.cirava.app.domain.safety.SafetyRepository
import javax.inject.Inject

/**
 * Re-authorizes a tapped target *now*, with the same evaluator every screen uses.
 * The notification that carried the target may be minutes or days old; whatever was
 * true then is not consulted. A safety alert is looked up by id and then authorized
 * as `ViewSafety` on its audience and subject; an alert that no longer exists — or
 * that this person may no longer see — is unavailable, and nothing from it is shown.
 */
class NotificationTargetResolver @Inject constructor(
    private val identity: IdentityRepository,
    private val authorization: CircleAuthorization,
    private val safety: SafetyRepository,
    private val messaging: MessagingService
) {
    suspend fun resolve(target: NotificationTarget): TargetResolution {
        val session = (identity.awaitSessionState() as? SessionState.Authenticated)?.session
            ?: return TargetResolution.RequiresSignIn
        return when (target) {
            is NotificationTarget.OpenCircle -> {
                val decision = authorization.authorize(session.accountId, Action.ViewCircle, Resource.CircleResource(target.circleId))
                if (decision.isOk) TargetResolution.Navigate(target) else TargetResolution.Unavailable
            }
            // A circle's notices are its members': somebody who has since left is told it is unavailable.
            is NotificationTarget.OpenAnnouncements -> {
                val decision = authorization.authorize(session.accountId, Action.ViewCircle, Resource.CircleResource(target.circleId))
                if (decision.isOk) TargetResolution.Navigate(target) else TargetResolution.Unavailable
            }
            is NotificationTarget.OpenSafetyAlert -> {
                val alert = safety.getAlert(target.alertId) ?: return TargetResolution.Unavailable
                val decision = authorization.authorize(session.accountId, Action.ViewSafety, Resource.SafetyResource(alert.audience, alert.subject))
                if (decision.isOk) TargetResolution.Navigate(target) else TargetResolution.Unavailable
            }
            is NotificationTarget.OpenConversation -> {
                // Session, ownership, membership, circle liveness and the interval: the service's one decision.
                if (messaging.authorizeView(session.accountId, target.conversationId).isAllowed) TargetResolution.Navigate(target) else TargetResolution.Unavailable
            }
            // A gathering is authorized by the **server**, on the fetch the detail screen makes:
            // `ViewGathering` needs the gathering's own row (its host and visibility), which only
            // the server has. Repeating that judgement here from a stale local copy could disagree
            // with it, and the disagreement would always favour showing too much — so this
            // navigates, and a gathering the person may not see comes back absent (docs/adr/0044).
            is NotificationTarget.OpenGathering -> TargetResolution.Navigate(target)
            NotificationTarget.OpenPlanner,
            NotificationTarget.OpenAutomations,
            NotificationTarget.OpenLocationSharing,
            NotificationTarget.OpenSession,
            NotificationTarget.OpenNotificationSettings,
            NotificationTarget.OpenSafety,
            NotificationTarget.OpenEmergencyContacts,
            NotificationTarget.OpenDriving -> TargetResolution.Navigate(target)
        }
    }
}
