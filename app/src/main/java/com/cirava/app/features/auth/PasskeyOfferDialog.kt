package com.cirava.app.features.auth

import com.cirava.app.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.cirava.app.core.design.CiravaSpacing

/**
 * The offer to enrol a passkey, raised once after an email-code sign-in (§75, docs/adr/0046).
 *
 * Here rather than buried in settings because this is the moment it lands: the person has just read a
 * six-digit code out of their email and typed it in. "Not now" is a real answer — enrolment stays in
 * the account screen forever — so the offer is made once and never nags.
 *
 * It promises nothing about whether the ceremony will work. If the relying party is misconfigured the
 * attempt fails with the honest reason from [AuthCopy], which names it as Cirava's fault rather than
 * the phone's.
 */
@Composable
fun PasskeyOfferDialog(onCreate: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.passkey_offer_skip_the_code_next_time)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
                Text(
                    stringResource(R.string.passkey_offer_a_passkey_signs_you_in_with_your_fingerp),
                    style = MaterialTheme.typography.bodyMedium
                )
                Text(
                    stringResource(R.string.passkey_offer_it_stays_in_your_password_manager_not_on),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onCreate, modifier = Modifier.testTag("passkeyOffer.create")) { Text(stringResource(R.string.passkey_offer_create_a_passkey)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag("passkeyOffer.later")) { Text(stringResource(R.string.passkey_offer_not_now)) }
        },
        modifier = Modifier.testTag("passkeyOffer")
    )
}
