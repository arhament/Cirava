package com.cirava.app.features.auth

import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import com.cirava.app.core.design.component.CiravaStateContainer
import com.cirava.app.core.design.component.DegradedBanner
import com.cirava.app.domain.identity.AuthAttemptState
import com.cirava.app.domain.identity.AuthenticationMethod
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.identity.UnavailableReason
import com.cirava.app.ui.theme.CiravaTheme

/**
 * The single entry point for signing in. It says why the user is here (never signed
 * in, session expired, revoked, locked) and what will happen next.
 *
 * Until a backend exists the attempt resolves to [AuthAttemptState.Unavailable], and
 * the screen says so in plain language instead of presenting a form that cannot
 * submit. That path — tap, attempt, state, message — is the same one a working
 * sign-in will take; only the repository's answer changes.
 */
@Composable
fun AuthEntryScreen(
    sessionState: SessionState,
    attemptState: AuthAttemptState,
    onSignIn: (AuthenticationMethod) -> Unit,
    modifier: Modifier = Modifier
) {
    SecureWindow()

    val (title, body) = when (sessionState) {
        is SessionState.Expired -> "Your session ended" to
            "For your safety, Cirava signs you out after a while. Sign in again to continue."
        SessionState.Revoked -> "This device was signed out" to
            "This session was ended from another device, or by you. Sign in again if that was expected."
        SessionState.RecoveryRequired -> "Let's get you back in" to
            "Your account needs a quick recovery step before it can be used on this device."
        SessionState.Locked -> "This account is paused" to
            "Cirava paused this account to protect it. Recovery will guide you from here."
        SessionState.Unauthenticated, is SessionState.Authenticated -> "Sign in to Cirava" to
            "Cirava uses a passkey — no password to remember or to be stolen. If your device " +
            "can't use passkeys, you'll sign in with a code sent to your email."
    }

    Scaffold(modifier = modifier.fillMaxSize()) { innerPadding ->
        CiravaStateContainer(modifier = Modifier.padding(innerPadding)) {
            Text(
                text = title,
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center
            )
            Text(
                text = body,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )

            when (attemptState) {
                is AuthAttemptState.Unavailable -> DegradedBanner(
                    message = when (attemptState.reason) {
                        UnavailableReason.NoBackend -> "Sign-in isn't available yet"
                        UnavailableReason.ServiceUnavailable -> "Sign-in is temporarily unavailable"
                    },
                    detail = when (attemptState.reason) {
                        UnavailableReason.NoBackend ->
                            "Cirava's account service is still being built. Nothing was sent."
                        UnavailableReason.ServiceUnavailable ->
                            "Cirava couldn't reach its account service. Try again in a moment."
                    }
                )
                is AuthAttemptState.Failed -> DegradedBanner(
                    message = "Sign-in didn't complete",
                    detail = attemptState.reason.name
                )
                AuthAttemptState.Idle, is AuthAttemptState.InProgress -> Unit
            }

            Button(
                onClick = { onSignIn(AuthenticationMethod.Passkey) },
                enabled = attemptState !is AuthAttemptState.InProgress
            ) {
                Text(if (attemptState is AuthAttemptState.InProgress) "Signing in…" else "Continue")
            }
        }
    }
}

/**
 * Blocks screenshots and screen recording while an authentication surface is visible.
 * Cheap, and it removes an easy channel for a code or a recovery hint to leak.
 */
@Composable
private fun SecureWindow() {
    val window = LocalActivity.current?.window ?: return
    DisposableEffect(window) {
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }
}

@Preview(name = "Auth entry · unavailable", showBackground = true)
@Composable
private fun AuthEntryPreview() {
    CiravaTheme {
        AuthEntryScreen(
            sessionState = SessionState.Unauthenticated,
            attemptState = AuthAttemptState.Unavailable(UnavailableReason.NoBackend),
            onSignIn = {}
        )
    }
}

@Preview(name = "Auth entry · expired · dark", showBackground = true)
@Composable
private fun AuthEntryExpiredPreview() {
    CiravaTheme(darkTheme = true) {
        AuthEntryScreen(
            sessionState = SessionState.Revoked,
            attemptState = AuthAttemptState.Idle,
            onSignIn = {}
        )
    }
}
