package com.cirava.app

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.cirava.app.domain.notification.AppForegroundState
import com.cirava.app.domain.notification.NotificationTargetCodec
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        offerTarget(intent)
        setContent {
            CiravaTheme {
                CiravaApp(pendingTargets = pendingTargets)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        offerTarget(intent)
    }

    override fun onStart() {
        super.onStart()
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
