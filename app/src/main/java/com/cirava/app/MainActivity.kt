package com.cirava.app

import com.cirava.app.R
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.cirava.app.domain.notification.AppForegroundState
import com.cirava.app.domain.notification.NotificationTargetCodec
import com.cirava.app.domain.circle.InvitationLink
import com.cirava.app.features.circles.PendingJoinStore
import com.cirava.app.features.notifications.PendingTargetStore
import com.cirava.app.ui.theme.CiravaTheme
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/**
 * Single-top so a tapped notification re-enters this instance through [onNewIntent]
 * instead of stacking activities. The intent carries a typed target and nothing else;
 * the navigation host re-authorizes it before showing anything (docs/adr/0018).
 */
@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    @Inject lateinit var foreground: AppForegroundState
    @Inject lateinit var pendingTargets: PendingTargetStore
    @Inject lateinit var pendingJoins: PendingJoinStore

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        offerTarget(intent)
        offerJoinLink(intent)
        setContent {
            CiravaTheme {
                CiravaApp(pendingTargets = pendingTargets, pendingJoins = pendingJoins, onShareLink = ::shareLink)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        offerTarget(intent)
        offerJoinLink(intent)
    }

    /** A `cirava://join/<token>` link: handed to the join screen through the store, never logged or kept in the intent. */
    private fun offerJoinLink(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme != InvitationLink.SCHEME || data.host != InvitationLink.HOST) return
        pendingJoins.offer(data.toString())
        intent.data = null
    }

    /** The system share sheet is the delivery channel: the person picks whom to send the link to (docs/adr/0034). */
    private fun shareLink(link: String) {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, getString(R.string.main_share_invitation_text, link))
        }
        startActivity(Intent.createChooser(send, getString(R.string.main_share_invitation_chooser)))
    }

    override fun onStart() {
        super.onStart()
        // The person may have switched between a 12- and a 24-hour clock while Cirava was away.
        com.cirava.app.core.design.component.PhoneClock.is24Hour = android.text.format.DateFormat.is24HourFormat(this)
        foreground.set(true)
    }

    override fun onStop() {
        foreground.set(false)
        super.onStop()
    }

    private fun offerTarget(intent: Intent?) {
        val target = NotificationTargetCodec.decode(
            intent?.getStringExtra(NotificationTargetCodec.KEY_TYPE),
            intent?.getStringExtra(NotificationTargetCodec.KEY_ID)
        ) ?: return
        pendingTargets.offer(target)
        // Consumed once: a rotation must not re-open the same target.
        intent?.removeExtra(NotificationTargetCodec.KEY_TYPE)
        intent?.removeExtra(NotificationTargetCodec.KEY_ID)
    }
}
