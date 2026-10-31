package com.cirava.app.features.circles

import com.cirava.app.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.core.design.component.DegradedBanner
import com.cirava.app.domain.circle.InvitationLink
import com.cirava.app.ui.theme.CiravaTheme

/**
 * Where an invitation link lands (docs/adr/0034): opened from a `cirava://join/…`
 * link, or pasted by hand. What joining means is stated before the button — the same
 * words the inviter saw — and the server decides whether the link still opens anything.
 */
@Composable
fun JoinCircleScreen(
    initialLink: String?,
    canJoin: Boolean,
    onJoin: (String) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    var text by rememberSaveable(initialLink) { mutableStateOf(initialLink ?: "") }
    val token = InvitationLink.parse(text)

    Scaffold(modifier = modifier.fillMaxSize()) { innerPadding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(innerPadding).padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.md),
            verticalArrangement = Arrangement.spacedBy(CiravaSpacing.md)
        ) {
            com.cirava.app.core.design.component.BackLink(stringResource(R.string.join_circle_back), onClick = onBack)
            Text(stringResource(R.string.join_circle_join_a_circle), style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
            Text(
                stringResource(R.string.join_circle_joining_makes_you_a_member_you_ll_see_wh),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (!canJoin) {
                DegradedBanner(
                    message = stringResource(R.string.join_circle_joining_isn_t_available_on_this_build),
                    detail = stringResource(R.string.join_circle_this_build_has_no_account_service_config)
                )
            }
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                label = { Text(stringResource(R.string.join_circle_invitation_link)) },
                singleLine = true,
                enabled = canJoin,
                modifier = Modifier.fillMaxWidth().testTag("join.link")
            )
            if (text.isNotBlank() && token == null) {
                Text(stringResource(R.string.join_circle_that_doesn_t_look_like_a_cirava_invitati), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            Button(onClick = { onJoin(text) }, enabled = canJoin && token != null, modifier = Modifier.testTag("join.submit")) { Text(stringResource(R.string.join_circle_join)) }
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun JoinPreview() {
    CiravaTheme { JoinCircleScreen(initialLink = "cirava://join/abcdefghijklmnopqrstuvwxyz0123456789", canJoin = true, onJoin = {}, onBack = {}) }
}
