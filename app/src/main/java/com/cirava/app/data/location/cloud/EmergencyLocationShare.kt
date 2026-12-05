package com.cirava.app.data.location.cloud

import com.cirava.app.data.identity.SessionAccess
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.Membership
import com.cirava.app.domain.circle.CircleRepository
import com.cirava.app.domain.circle.MembershipState
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AccountOutcome
import com.cirava.contract.v1.CreateLocationGrantRequest
import kotlinx.coroutines.flow.first
import java.time.Duration
import java.util.Optional
import javax.inject.Inject
import javax.inject.Singleton

/**
 * "Let them see where I am" when somebody asks for help (5 Dec 2026, `docs/product/cirava-vs-life360.md` gap 2).
 *
 * Before this, an alert carried no position and the alert screen said so: a circle could learn that somebody
 * needed help and have no idea where they were, unless that person happened to share already.
 *
 * ### Why it is an ordinary grant
 *
 * Cirava's rule is that nothing shares a location except the person's own choice (docs/adr/0003, 0012). So this
 * is not a hidden override that lights up a position whatever the settings say: it is the choice itself, made at
 * the moment of asking, through a switch on the help dialog that the person can turn off before sending. What it
 * creates is the same time-limited grant a person could make on the sharing screen, to each active member of the
 * circle they asked, visible and revocable there like any other, and over by itself after [DEFAULT_VALIDITY].
 *
 * The server keeps a longer grant that already exists (it answers with the effective one), so asking for help
 * never shortens sharing somebody already had.
 */
@Singleton
class EmergencyLocationShare @Inject constructor(
    api: Optional<RemoteLocationApi>,
    private val session: SessionAccess,
    private val circles: CircleRepository,
    private val cloud: LocationCloudService,
    private val settings: LocationSharingSettings
) {
    private val api: RemoteLocationApi? = api.orElse(null)

    /** Whether this build can share a location at all; the dialog offers the switch only then. */
    val available: Boolean get() = api != null

    /** What happened: how many people can now see the person, and how many could not be added. */
    data class Outcome(val shared: Int, val failed: Int) {
        val nothing: Boolean get() = shared == 0
    }

    suspend fun shareWith(me: AccountId, circle: CircleId, validFor: Duration = DEFAULT_VALIDITY): Outcome {
        val api = api ?: return Outcome(0, 0)
        val targets = recipients(circles.observeMemberships(circle).first(), me)
        var shared = 0; var failed = 0
        for (recipient in targets) {
            val r = session.withAccess { api.grant(it, circle.value, CreateLocationGrantRequest(recipient.value, validFor.seconds)) }
            if (r is AccountOutcome.Ok) shared++ else failed++
        }
        if (shared > 0) {
            // Sharing on, so the phone actually sends while it can; precision and "keep sharing when closed" stay
            // as the person set them.
            settings.update { it.copy(decision = SharingDecision.Enabled) }
            cloud.refreshVisibility()
        }
        return Outcome(shared, failed)
    }

    companion object {
        /** Long enough to be found and helped; short enough that a moment of need is not a standing arrangement. */
        val DEFAULT_VALIDITY: Duration = Duration.ofHours(1)

        /** Everyone active in the circle except the person asking. Pure, so it is tested without a server. */
        fun recipients(memberships: List<Membership>, me: AccountId): List<AccountId> =
            memberships.filter { it.state == MembershipState.Active && it.accountId != me }.map { it.accountId }.distinct()
    }
}
