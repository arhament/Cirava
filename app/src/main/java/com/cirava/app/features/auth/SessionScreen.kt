package com.cirava.app.features.auth

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import com.cirava.app.core.design.component.CiravaStateContainer
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AuthenticationMethod
import com.cirava.app.domain.identity.DeviceId
import com.cirava.app.domain.identity.Session
import com.cirava.app.ui.theme.CiravaTheme
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/**
 * The signed-in state, and the way out of it.
 *
 * This is the seed of the future account/devices area: it shows what the app knows
 * about the session and offers sign-out prominently. Sign-out is never hidden.
 */
@Composable
fun SessionScreen(
    session: Session,
    onSignOut: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenNotifications: (() -> Unit)? = null
) {
    val expires = DateTimeFormatter
        .ofLocalizedDateTime(FormatStyle.MEDIUM)
        .withZone(ZoneId.systemDefault())
        .format(session.expiresAt)
    val method = when (session.method) {
        AuthenticationMethod.Passkey -> "a passkey"
        AuthenticationMethod.EmailCode -> "an email code"
        AuthenticationMethod.Google -> "Google"
    }

    Scaffold(modifier = modifier.fillMaxSize()) { innerPadding ->
        CiravaStateContainer(modifier = Modifier.padding(innerPadding)) {
            Text(
                text = "You're signed in",
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center
            )
            Text(
                text = "Signed in with $method on this device. This session ends $expires " +
                    "unless you sign out first.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
            onOpenNotifications?.let { open ->
                OutlinedButton(onClick = open) { Text("Notifications") }
            }
            OutlinedButton(onClick = onSignOut) {
                Text("Sign out of this device")
            }
        }
    }
}

@Preview(name = "Session · light", showBackground = true)
@Composable
private fun SessionPreview() {
    CiravaTheme {
        SessionScreen(
            session = Session(
                accountId = AccountId("acct_preview"),
                deviceId = DeviceId("dev_preview"),
                method = AuthenticationMethod.Passkey,
                issuedAt = Instant.parse("2026-09-15T08:00:00Z"),
                expiresAt = Instant.parse("2026-10-15T08:00:00Z")
            ),
            onSignOut = {}
        )
    }
}
