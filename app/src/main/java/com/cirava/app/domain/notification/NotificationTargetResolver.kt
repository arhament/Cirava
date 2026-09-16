package com.cirava.app.domain.notification

import com.cirava.app.domain.circle.service.CircleAuthorization
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.permission.Action
import com.cirava.app.domain.permission.Resource
import javax.inject.Inject

/**
 * Re-authorizes a tapped target *now*, with the same evaluator every screen uses.
 * The notification that carried the target may be minutes or days old; whatever was
 * true then is not consulted.
 */
class NotificationTargetResolver @Inject constructor(
    private val identity: IdentityRepository,
    private val authorization: CircleAuthorization
) {
    suspend fun resolve(target: NotificationTarget): TargetResolution {
        val session = (identity.awaitSessionState() as? SessionState.Authenticated)?.session
            ?: return TargetResolution.RequiresSignIn
        return when (target) {
            is NotificationTarget.OpenCircle -> {
                val decision = authorization.authorize(session.accountId, Action.ViewCircle, Resource.CircleResource(target.circleId))
                if (decision.isOk) TargetResolution.Navigate(target) else TargetResolution.Unavailable
            }
            NotificationTarget.OpenLocationSharing,
            NotificationTarget.OpenSession,
            NotificationTarget.OpenNotificationSettings -> TargetResolution.Navigate(target)
        }
    }
}
