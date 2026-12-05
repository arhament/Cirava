package com.cirava.app.features.auth

import com.cirava.app.core.text.resolve
import com.cirava.app.core.text.res
import com.cirava.app.core.text.UiText
import com.cirava.app.R
import androidx.compose.ui.res.stringResource
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.cirava.app.core.design.component.CiravaStateContainer
import com.cirava.app.core.design.component.DegradedBanner
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AccountSummary
import com.cirava.app.domain.identity.AuthenticationMethod
import com.cirava.app.domain.identity.DeviceId
import com.cirava.app.domain.identity.DeviceSession
import com.cirava.app.domain.identity.RegisteredPasskey
import com.cirava.app.domain.identity.SecurityEvent
import com.cirava.app.domain.identity.Session
import com.cirava.app.domain.notification.PushState
import com.cirava.app.ui.theme.CiravaTheme
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/**
 * The signed-in person's account (docs/adr/0033): the session on this device, every
 * device that is signed in, the passkeys that can sign in, the security history, and
 * the ways out — sign out here, sign out everywhere else, delete the account.
 * Everything shown comes from the server on this visit; offline, nothing is
 * presented as known.
 */
@Composable
fun SessionScreen(
    session: Session,
    state: AccountUiState,
    busy: Boolean,
    onSignOut: () -> Unit,
    onRevokeSession: (sessionId: String, deviceName: String) -> Unit,
    onSignOutEverywhereElse: () -> Unit,
    onAddPasskey: (activity: android.content.Context, name: String) -> Unit,
    onRemovePasskey: (activity: android.content.Context, credentialId: String) -> Unit,
    onRemoveAllPasskeys: (activity: android.content.Context) -> Unit,
    onDeleteAccount: () -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenNotifications: (() -> Unit)? = null,
    pushState: PushState? = null,
    /** Whether a passkey ceremony can work here, and if not why (docs/adr/0046). Null until checked. */
    passkeyReadiness: PasskeyReadiness? = null,
    onCheckPasskeySetup: ((android.content.Context) -> Unit)? = null,
    /** What the server keeps, download it all, delete the location trail (docs/adr/0051). */
    onOpenPrivacy: (() -> Unit)? = null
) {
    val activity = LocalActivity.current ?: LocalContext.current
    val dateTime = remember { com.cirava.app.core.design.component.PhoneClock.dateAndTimeFormatter().withZone(ZoneId.systemDefault()) }
    val method = when (session.method) {
        AuthenticationMethod.Passkey -> stringResource(R.string.session_a_passkey)
        AuthenticationMethod.EmailCode -> stringResource(R.string.session_an_email_code)
        AuthenticationMethod.Google -> stringResource(R.string.session_google)
    }
    var confirmDelete by remember { mutableStateOf(false) }

    Scaffold(modifier = modifier.fillMaxSize()) { innerPadding ->
        Column(
            modifier = Modifier.padding(innerPadding).fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(stringResource(R.string.session_you_re_signed_in), style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface, textAlign = TextAlign.Center)
            Text(
                text = stringResource(R.string.session_signed_in_with_on_this_device, method, dateTime.format(session.expiresAt)),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center
            )
            pushState?.let { push ->
                Text(
                    text = pushStatusText(push, dateTime).resolve(),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center,
                    modifier = Modifier.testTag("account.push")
                )
            }

            when (state) {
                AccountUiState.Loading -> Text(stringResource(R.string.session_checking_with_cirava), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                AccountUiState.Offline -> DegradedBanner(
                    message = stringResource(R.string.session_couldn_t_reach_cirava),
                    detail = stringResource(R.string.session_your_devices_and_passkeys_can_t_be_shown),
                    actionLabel = stringResource(R.string.session_try_again), onAction = onRetry
                )
                is AccountUiState.Failed -> DegradedBanner(message = stringResource(R.string.session_something_went_wrong), detail = state.message.resolve(), actionLabel = stringResource(R.string.session_try_again), onAction = onRetry)
                is AccountUiState.Content -> AccountSections(
                    state, busy, dateTime, onRevokeSession, onSignOutEverywhereElse,
                    { name -> onAddPasskey(activity, name) },
                    { id -> onRemovePasskey(activity, id) },
                    { onRemoveAllPasskeys(activity) },
                    passkeyReadiness,
                    onCheckPasskeySetup?.let { check -> { check(activity) } }
                )
            }

            HorizontalDivider()
            onOpenNotifications?.let { open -> OutlinedButton(onClick = open) { Text(stringResource(R.string.session_notifications)) } }
            onOpenPrivacy?.let { open -> OutlinedButton(onClick = open, modifier = Modifier.testTag("account.privacy")) { Text(stringResource(R.string.session_privacy_data)) } }
            OutlinedButton(onClick = onSignOut, modifier = Modifier.testTag("account.signOut")) { Text(stringResource(R.string.session_sign_out_of_this_device)) }
            TextButton(onClick = { confirmDelete = true }, enabled = state is AccountUiState.Content && !busy, modifier = Modifier.testTag("account.delete")) {
                Text(stringResource(R.string.session_delete_my_account), color = MaterialTheme.colorScheme.error)
            }
        }
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(R.string.session_delete_your_account)) },
            text = {
                Text(
                    stringResource(R.string.session_cirava_will_sign_out_every_device_now_an)
                )
            },
            confirmButton = { TextButton(onClick = { confirmDelete = false; onDeleteAccount() }, modifier = Modifier.testTag("account.delete.confirm")) { Text(stringResource(R.string.session_delete_in_7_days), color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text(stringResource(R.string.session_keep_my_account)) } }
        )
    }
}

@Composable
private fun AccountSections(
    content: AccountUiState.Content,
    busy: Boolean,
    dateTime: DateTimeFormatter,
    onRevokeSession: (String, String) -> Unit,
    onSignOutEverywhereElse: () -> Unit,
    onAddPasskey: (String) -> Unit,
    onRemovePasskey: (String) -> Unit,
    onRemoveAllPasskeys: () -> Unit,
    passkeyReadiness: PasskeyReadiness?,
    onCheckPasskeySetup: (() -> Unit)?
) {
    val shortDate = remember { DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withZone(ZoneId.systemDefault()) }

    SectionTitle(stringResource(R.string.session_account))
    Text(content.account.email, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.testTag("account.email"))
    Text(stringResource(R.string.session_member_since, shortDate.format(content.account.createdAt)), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

    SectionTitle(stringResource(R.string.session_passkeys))
    if (content.account.passkeys.isEmpty()) {
        Text(stringResource(R.string.session_no_passkey_yet_a_passkey_lets_you_sign_i), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
    }
    content.account.passkeys.forEach { key ->
        val passkeyDescription = stringResource(R.string.session_passkey_named, key.name)
        Row(modifier = Modifier.fillMaxWidth().semantics { contentDescription = passkeyDescription }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Column(modifier = Modifier.weight(1f)) {
                Text(key.name, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                Text(
                    (key.lastUsedAt?.let { stringResource(R.string.session_passkey_added_last_used, shortDate.format(key.createdAt), shortDate.format(it)) }
                        ?: stringResource(R.string.session_passkey_added, shortDate.format(key.createdAt))) +
                        if (key.backedUp) stringResource(R.string.session_synced) else "",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            TextButton(onClick = { onRemovePasskey(key.credentialId) }, enabled = !busy) { Text(stringResource(R.string.session_remove)) }
        }
    }
    val thisPhone = stringResource(R.string.session_this_phone)
    OutlinedButton(onClick = { onAddPasskey(android.os.Build.MODEL ?: thisPhone) }, enabled = !busy, modifier = Modifier.testTag("account.addPasskey")) { Text(stringResource(R.string.session_add_a_passkey_on_this_phone)) }
    if (content.account.passkeys.size > 1) {
        TextButton(onClick = onRemoveAllPasskeys, enabled = !busy, modifier = Modifier.testTag("account.removeAllPasskeys")) {
            Text(stringResource(R.string.session_remove_every_passkey), color = MaterialTheme.colorScheme.error)
        }
    }
    PasskeySetupSection(passkeyReadiness, onCheckPasskeySetup, busy)

    SectionTitle(stringResource(R.string.session_devices))
    content.sessions.forEach { s ->
        val deviceDescription = if (s.current) stringResource(R.string.session_device_named_this_device, s.deviceName) else stringResource(R.string.session_device_named, s.deviceName)
        Row(modifier = Modifier.fillMaxWidth().semantics { contentDescription = deviceDescription }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Column(modifier = Modifier.weight(1f)) {
                Text(if (s.current) stringResource(R.string.session_device_this_device, s.deviceName) else s.deviceName, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                Text(
                    stringResource(R.string.session_device_signed_in_with_last_seen, shortDate.format(s.createdAt), methodName(s.method).resolve(), dateTime.format(s.lastSeenAt)),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (!s.current) TextButton(onClick = { onRevokeSession(s.sessionId, s.deviceName) }, enabled = !busy) { Text(stringResource(R.string.session_sign_out)) }
        }
    }
    if (content.sessions.count { !it.current } > 0) {
        OutlinedButton(onClick = onSignOutEverywhereElse, enabled = !busy, modifier = Modifier.testTag("account.signOutOthers")) { Text(stringResource(R.string.session_sign_out_everywhere_else)) }
    }

    SectionTitle(stringResource(R.string.session_security_history))
    content.history.take(10).forEach { e ->
        Text(
            stringResource(R.string.session_history_line, dateTime.format(e.at), historyLine(e).resolve()),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(text, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
}

private fun methodName(method: AuthenticationMethod?): UiText = when (method) {
    AuthenticationMethod.Passkey -> res(R.string.session_method_passkey)
    AuthenticationMethod.EmailCode -> res(R.string.session_method_email_code)
    AuthenticationMethod.Google -> res(R.string.session_method_google)
    null -> res(R.string.session_method_unknown)
}

/** A security event, with the device it happened on when the server named one. */
private fun historyLine(e: SecurityEvent): UiText {
    val on = e.deviceName
    fun line(plain: Int, onDevice: Int, vararg args: Any): UiText = if (on == null) res(plain, *args) else res(onDevice, *args, on)
    return when (e.kind) {
        "AccountCreated" -> line(R.string.session_history_account_created, R.string.session_history_account_created_on)
        "SignedIn" -> line(R.string.session_history_signed_in, R.string.session_history_signed_in_on, methodName(e.method))
        "SignedOut" -> line(R.string.session_history_signed_out, R.string.session_history_signed_out_on)
        "SessionRevoked" -> line(R.string.session_history_session_revoked, R.string.session_history_session_revoked_on)
        "SessionsRevokedAll" -> line(R.string.session_history_sessions_revoked_all, R.string.session_history_sessions_revoked_all_on)
        "RefreshReuseDetected" -> line(R.string.session_history_refresh_reuse, R.string.session_history_refresh_reuse_on)
        "RefreshRefused" -> line(R.string.session_history_refresh_refused, R.string.session_history_refresh_refused_on)
        "PasskeyAdded" -> line(R.string.session_history_passkey_added, R.string.session_history_passkey_added_on)
        "PasskeyRemoved" -> line(R.string.session_history_passkey_removed, R.string.session_history_passkey_removed_on)
        "PasskeyRenamed" -> line(R.string.session_history_passkey_renamed, R.string.session_history_passkey_renamed_on)
        "DeletionRequested" -> line(R.string.session_history_deletion_requested, R.string.session_history_deletion_requested_on)
        "DeletionCancelled" -> line(R.string.session_history_deletion_cancelled, R.string.session_history_deletion_cancelled_on)
        "AccountLocked" -> res(R.string.session_history_account_locked)
        "PersonBlocked" -> line(R.string.session_history_person_blocked, R.string.session_history_person_blocked_on)
        "PersonUnblocked" -> line(R.string.session_history_person_unblocked, R.string.session_history_person_unblocked_on)
        "TermsAccepted" -> line(R.string.session_history_terms_accepted, R.string.session_history_terms_accepted_on)
        // A kind this build doesn't know yet: its code, which is better than nothing.
        else -> UiText.Raw(e.kind)
    }
}

/** One honest line about whether this phone can be woken (docs/adr/0036). Never a token, never a project id. */
internal fun pushStatusText(state: PushState, dateTime: DateTimeFormatter): UiText = when (state) {
    is PushState.Registered -> res(R.string.session_push_registered, dateTime.format(state.at))
    PushState.Registering -> res(R.string.session_push_registering)
    PushState.AwaitingToken -> res(R.string.session_push_awaiting_token)
    PushState.SignedOut -> res(R.string.session_push_signed_out)
    is PushState.Unavailable -> res(R.string.session_push_unavailable, state.reason)
}

@Preview(name = "Session · light", showBackground = true)
@Composable
private fun SessionPreview() {
    val now = Instant.parse("2026-09-19T08:00:00Z")
    CiravaTheme {
        SessionScreen(
            session = Session(AccountId("acct_preview"), DeviceId("dev_preview"), AuthenticationMethod.Passkey, now, now.plusSeconds(30L * 86_400)),
            state = AccountUiState.Content(
                AccountSummary(AccountId("acct_preview"), "ana@example.com", stringResource(R.string.session_active), now, null, listOf(RegisteredPasskey("k1", stringResource(R.string.session_xiaomi_14), now, now, true))),
                listOf(DeviceSession("s1", DeviceId("d1"), stringResource(R.string.session_xiaomi_14), "android", AuthenticationMethod.Passkey, now, now, true), DeviceSession("s2", DeviceId("d2"), stringResource(R.string.session_tablet), "android", AuthenticationMethod.EmailCode, now, now, false)),
                listOf(SecurityEvent(stringResource(R.string.session_signedin), now, stringResource(R.string.session_xiaomi_14), AuthenticationMethod.Passkey), SecurityEvent(stringResource(R.string.session_accountcreated), now, stringResource(R.string.session_xiaomi_14), AuthenticationMethod.EmailCode))
            ),
            busy = false, onSignOut = {}, onRevokeSession = { _, _ -> }, onSignOutEverywhereElse = {}, onAddPasskey = { _, _ -> },
            onRemovePasskey = { _, _ -> }, onRemoveAllPasskeys = {}, onDeleteAccount = {}, onRetry = {}
        )
    }
}

/**
 * Why a passkey will or will not work here (docs/adr/0046).
 *
 * This exists because finding the real fault the first time took reading the backend configuration,
 * probing two endpoints and hashing a signing certificate by hand. Everything below is already public —
 * a relying-party host, a package name and a certificate fingerprint are what an app association file
 * exists to publish — so none of it is a disclosure, and all of it is what somebody needs to fix a
 * deployment.
 *
 * Off by default: it is checked when asked for, because the sign-in path must not depend on it.
 */
@Composable
private fun PasskeySetupSection(readiness: PasskeyReadiness?, onCheck: (() -> Unit)?, busy: Boolean) {
    if (onCheck == null) return
    TextButton(onClick = onCheck, enabled = !busy, modifier = Modifier.testTag("account.checkPasskeySetup")) {
        Text(if (readiness == null) stringResource(R.string.session_check_passkey_setup) else stringResource(R.string.session_check_again))
    }
    readiness ?: return
    if (readiness.ready) {
        Text(
            readiness.relyingParty?.let { stringResource(R.string.session_passkey_setup_ok_for, it) } ?: stringResource(R.string.session_passkey_setup_ok),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("account.passkeySetup.ok")
        )
        return
    }
    DegradedBanner(
        message = stringResource(R.string.session_passkeys_can_t_work_on_this_build_yet),
        detail = readiness.problems.map { problemText(it).resolve() }.joinToString(" "),
        modifier = Modifier.testTag("account.passkeySetup.problems")
    )
    // The two facts a deployment needs, and cannot get from anywhere else on the phone.
    readiness.signing?.let { s ->
        Text(
            stringResource(R.string.session_passkey_signing_facts, s.packageName, s.sha256Fingerprint, s.apkKeyHashOrigin),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("account.passkeySetup.signing")
        )
    }
    readiness.serverProblemCodes.forEach {
        Text(stringResource(R.string.session_passkey_server_problem_item, AuthCopy.configurationProblem(it).resolve()), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun problemText(problem: PasskeyReadinessProblem): UiText = when (problem) {
    PasskeyReadinessProblem.ServerRelyingPartyNotUsable -> res(R.string.session_passkey_problem_rp_not_usable)
    PasskeyReadinessProblem.ServerOriginNotHttps -> res(R.string.session_passkey_problem_origin_not_https)
    PasskeyReadinessProblem.ServerPublishesNoCertificate -> res(R.string.session_passkey_problem_no_certificate)
    PasskeyReadinessProblem.ServerHasNoAndroidOrigin -> res(R.string.session_passkey_problem_no_android_origin)
    PasskeyReadinessProblem.PackageMismatch -> res(R.string.session_passkey_problem_package_mismatch)
    PasskeyReadinessProblem.ThisBuildCertificateNotPublished -> res(R.string.session_passkey_problem_certificate_not_published)
    PasskeyReadinessProblem.SigningUnreadable -> res(R.string.session_passkey_problem_signing_unreadable)
}
