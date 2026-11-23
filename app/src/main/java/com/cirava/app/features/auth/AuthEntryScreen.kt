package com.cirava.app.features.auth

import com.cirava.app.core.text.resolve
import com.cirava.app.R
import androidx.compose.ui.res.stringResource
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
        is SessionState.Expired -> stringResource(R.string.auth_entry_title_expired) to
            stringResource(R.string.auth_entry_for_your_safety_cirava_signs_you_out_aft)
        SessionState.Revoked -> stringResource(R.string.auth_entry_title_revoked) to
            stringResource(R.string.auth_entry_this_session_was_ended_from_another_devi)
        SessionState.RecoveryRequired -> stringResource(R.string.auth_entry_title_recovery) to
            stringResource(R.string.auth_entry_your_account_is_waiting_to_be_deleted_si)
        SessionState.Locked -> stringResource(R.string.auth_entry_title_locked) to
            stringResource(R.string.auth_entry_cirava_paused_this_account_to_protect_it)
        SessionState.Unauthenticated, is SessionState.Authenticated -> stringResource(R.string.auth_entry_title_sign_in) to
            stringResource(R.string.auth_entry_body_sign_in)
    }

    Scaffold(modifier = modifier.fillMaxSize()) { innerPadding ->
        CiravaStateContainer(modifier = Modifier.padding(innerPadding)) {
            Text(text = title, style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface, textAlign = TextAlign.Center)
            Text(text = body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)

            when (attemptState) {
                is AuthAttemptState.AwaitingCode -> CodeStep(attemptState, codeFailure, onVerifyCode, onCancel)
                is AuthAttemptState.InProgress -> Text(stringResource(R.string.auth_entry_working), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
        label = { Text(stringResource(R.string.auth_entry_email)) },
        singleLine = true,
        enabled = enabled,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Done),
        modifier = Modifier.fillMaxWidth().testTag("auth.email")
    )
    Button(onClick = { onRequestCode(email) }, enabled = enabled && email.isNotBlank(), modifier = Modifier.testTag("auth.sendCode")) {
        Text(stringResource(R.string.auth_entry_send_me_a_code))
    }
    OutlinedButton(onClick = onUsePasskey, enabled = enabled, modifier = Modifier.testTag("auth.passkey")) {
        Text(stringResource(R.string.auth_entry_use_a_passkey))
    }
}

@Composable
private fun CodeStep(state: AuthAttemptState.AwaitingCode, failure: AuthFailure?, onVerify: (String) -> Unit, onCancel: () -> Unit) {
    var code by rememberSaveable { mutableStateOf("") }
    val until = com.cirava.app.core.design.component.PhoneClock.shortTime().withZone(ZoneId.systemDefault()).format(state.expiresAt)
    Text(
        text = stringResource(R.string.auth_entry_code_sent, state.email, until),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center
    )
    failure?.let { DegradedBanner(message = AuthCopy.headline(it).resolve(), detail = AuthCopy.detail(it)?.resolve()) }
    OutlinedTextField(
        value = code,
        onValueChange = { code = it.filter { c -> c.isDigit() }.take(6) },
        label = { Text(stringResource(R.string.auth_entry_code)) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Done),
        modifier = Modifier.fillMaxWidth().testTag("auth.code")
    )
    Button(onClick = { onVerify(code) }, enabled = code.length == 6, modifier = Modifier.testTag("auth.verify")) { Text(stringResource(R.string.auth_entry_sign_in)) }
    TextButton(onClick = onCancel, modifier = Modifier.testTag("auth.cancel")) { Text(stringResource(R.string.auth_entry_use_a_different_email)) }
}

@Composable
private fun AttemptBanner(state: AuthAttemptState) {
    when (state) {
        is AuthAttemptState.Unavailable -> DegradedBanner(
            message = when (state.reason) {
                UnavailableReason.NoBackend -> stringResource(R.string.auth_entry_sign_in_isn_t_available_on_this_build)
                UnavailableReason.ServiceUnavailable -> stringResource(R.string.auth_entry_sign_in_is_temporarily_unavailable)
            },
            detail = when (state.reason) {
                UnavailableReason.NoBackend -> stringResource(R.string.auth_entry_this_build_has_no_account_service_config)
                UnavailableReason.ServiceUnavailable -> stringResource(R.string.auth_entry_cirava_couldn_t_reach_its_account_servic)
            }
        )
        // One source of copy for every failure (docs/adr/0046): this screen and the account screen
        // used to word the same causes differently, and neither covered most of them.
        is AuthAttemptState.Failed -> DegradedBanner(
            message = AuthCopy.headline(state.reason).resolve(),
            detail = AuthCopy.detail(state.reason)?.resolve()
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
