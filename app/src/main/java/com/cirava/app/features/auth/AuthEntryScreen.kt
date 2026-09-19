package com.cirava.app.features.auth

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import com.cirava.app.core.design.component.CiravaStateContainer
import com.cirava.app.core.design.component.DegradedBanner
import com.cirava.app.core.design.component.SecureWindow
import com.cirava.app.domain.identity.AuthAttemptState
import com.cirava.app.domain.identity.AuthFailure
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.identity.UnavailableReason
import com.cirava.app.ui.theme.CiravaTheme
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/**
 * The single entry point for signing in (ADR 0004, docs/adr/0033). It says why the
 * person is here (never signed in, session expired, revoked, locked) and offers the two
 * real ways in: a passkey on this device, or a code sent to an email address. One
 * attempt at a time; every outcome is said in plain language; nothing is ever shown
 * as done that the server did not confirm.
 */
@Composable
fun AuthEntryScreen(
    sessionState: SessionState,
    attemptState: AuthAttemptState,
    codeFailure: AuthFailure?,
    onRequestCode: (String) -> Unit,
    onVerifyCode: (String) -> Unit,
    onUsePasskey: (android.content.Context) -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier
) {
    SecureWindow()
    val activity = LocalActivity.current ?: LocalContext.current

    val (title, body) = when (sessionState) {
        is SessionState.Expired -> "Your session ended" to
            "For your safety, Cirava signs you out after a while. Sign in again to continue."
        SessionState.Revoked -> "This device was signed out" to
            "This session was ended from another device, or by you. Sign in again if that was expected."
        SessionState.RecoveryRequired -> "Let's get you back in" to
            "Your account is waiting to be deleted. Signing in again with your email keeps it — nothing has been removed yet."
        SessionState.Locked -> "This account is paused" to
            "Cirava paused this account to protect it. Sign-in isn't possible until it's reviewed."
        SessionState.Unauthenticated, is SessionState.Authenticated -> "Sign in to Cirava" to
            "Cirava uses a passkey — no password to remember or to be stolen. If this device " +
            "can't use passkeys yet, sign in with a code sent to your email."
    }

    Scaffold(modifier = modifier.fillMaxSize()) { innerPadding ->
        CiravaStateContainer(modifier = Modifier.padding(innerPadding)) {
            Text(text = title, style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface, textAlign = TextAlign.Center)
            Text(text = body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)

            when (attemptState) {
                is AuthAttemptState.AwaitingCode -> CodeStep(attemptState, codeFailure, onVerifyCode, onCancel)
                is AuthAttemptState.InProgress -> Text("Working…", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                else -> {
                    AttemptBanner(attemptState)
                    if (sessionState != SessionState.Locked) {
                        EmailStep(
                            enabled = attemptState !is AuthAttemptState.Unavailable || attemptState.reason != UnavailableReason.NoBackend,
                            onRequestCode = onRequestCode,
                            onUsePasskey = { onUsePasskey(activity) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun EmailStep(enabled: Boolean, onRequestCode: (String) -> Unit, onUsePasskey: () -> Unit) {
    var email by rememberSaveable { mutableStateOf("") }
    OutlinedTextField(
        value = email,
        onValueChange = { email = it },
        label = { Text("Email") },
        singleLine = true,
        enabled = enabled,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Done),
        modifier = Modifier.fillMaxWidth().testTag("auth.email")
    )
    Button(onClick = { onRequestCode(email) }, enabled = enabled && email.isNotBlank(), modifier = Modifier.testTag("auth.sendCode")) {
        Text("Send me a code")
    }
    OutlinedButton(onClick = onUsePasskey, enabled = enabled, modifier = Modifier.testTag("auth.passkey")) {
        Text("Use a passkey")
    }
}

@Composable
private fun CodeStep(state: AuthAttemptState.AwaitingCode, failure: AuthFailure?, onVerify: (String) -> Unit, onCancel: () -> Unit) {
    var code by rememberSaveable { mutableStateOf("") }
    val until = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withZone(ZoneId.systemDefault()).format(state.expiresAt)
    Text(
        text = "We sent a 6-digit code to ${state.email}. It works until $until and only once.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center
    )
    failure?.let {
        DegradedBanner(
            message = when (it) {
                AuthFailure.InvalidCode -> "That code isn't right"
                AuthFailure.NetworkUnavailable -> "Couldn't reach Cirava"
                else -> "Sign-in didn't complete"
            },
            detail = when (it) {
                AuthFailure.InvalidCode -> "Check the email and try again. After five wrong tries you'll need a new code."
                AuthFailure.NetworkUnavailable -> "Nothing was checked. Try again when you're back online."
                else -> null
            }
        )
    }
    OutlinedTextField(
        value = code,
        onValueChange = { code = it.filter { c -> c.isDigit() }.take(6) },
        label = { Text("Code") },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Done),
        modifier = Modifier.fillMaxWidth().testTag("auth.code")
    )
    Button(onClick = { onVerify(code) }, enabled = code.length == 6, modifier = Modifier.testTag("auth.verify")) { Text("Sign in") }
    TextButton(onClick = onCancel, modifier = Modifier.testTag("auth.cancel")) { Text("Use a different email") }
}

@Composable
private fun AttemptBanner(state: AuthAttemptState) {
    when (state) {
        is AuthAttemptState.Unavailable -> DegradedBanner(
            message = when (state.reason) {
                UnavailableReason.NoBackend -> "Sign-in isn't available on this build"
                UnavailableReason.ServiceUnavailable -> "Sign-in is temporarily unavailable"
            },
            detail = when (state.reason) {
                UnavailableReason.NoBackend -> "This build has no account service configured. Nothing was sent."
                UnavailableReason.ServiceUnavailable -> "Cirava couldn't reach its account service. Try again in a moment."
            }
        )
        is AuthAttemptState.Failed -> DegradedBanner(
            message = when (state.reason) {
                AuthFailure.InvalidEmail -> "That doesn't look like an email address"
                AuthFailure.ExpiredCode -> "That code can't be used any more"
                AuthFailure.RateLimited -> "Too many tries for now"
                AuthFailure.PasskeyCancelled -> "Passkey sign-in was cancelled"
                AuthFailure.PasskeyUnavailable -> "Passkeys aren't available on this device yet"
                AuthFailure.PasskeyNotRegistered -> "No Cirava passkey on this device"
                AuthFailure.AccountLocked -> "This account is paused"
                AuthFailure.NetworkUnavailable -> "Couldn't reach Cirava"
                AuthFailure.InvalidCode, AuthFailure.Unexpected -> "Sign-in didn't complete"
            },
            detail = when (state.reason) {
                AuthFailure.ExpiredCode -> "Ask for a new code and use it within ten minutes."
                AuthFailure.RateLimited -> "Wait a few minutes before asking for another code."
                AuthFailure.PasskeyUnavailable -> "Sign in with an email code; you can add a passkey from your account afterwards."
                AuthFailure.PasskeyNotRegistered -> "Sign in with an email code, then add a passkey from your account."
                AuthFailure.NetworkUnavailable -> "Nothing was sent. Check your connection and try again."
                AuthFailure.Unexpected -> "Cirava answered in a way this app didn't expect. Try again in a moment."
                else -> null
            }
        )
        else -> Unit
    }
}

@Preview(name = "Auth entry · email step", showBackground = true)
@Composable
private fun AuthEntryPreview() {
    CiravaTheme {
        AuthEntryScreen(SessionState.Unauthenticated, AuthAttemptState.Idle, null, {}, {}, {}, {})
    }
}

@Preview(name = "Auth entry · code step · dark", showBackground = true)
@Composable
private fun AuthEntryCodePreview() {
    CiravaTheme(darkTheme = true) {
        AuthEntryScreen(
            SessionState.Revoked,
            AuthAttemptState.AwaitingCode("ana@example.com", Instant.parse("2026-09-19T10:10:00Z")),
            AuthFailure.InvalidCode, {}, {}, {}, {}
        )
    }
}
