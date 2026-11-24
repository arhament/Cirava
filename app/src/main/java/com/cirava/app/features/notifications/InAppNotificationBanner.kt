package com.cirava.app.features.notifications

import com.cirava.app.core.text.resolve
import com.cirava.app.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.domain.notification.InAppMessage
import com.cirava.app.ui.theme.LocalCiravaExtendedColors

/**
 * The in-app delivery path: the same lines a system notification would carry, shown
 * as banners while the person is looking at the app. "Open" routes through the same
 * re-authorization a tapped notification gets; "Dismiss" just clears the line.
 */
@Composable
fun InAppNotificationBanners(
    messages: List<InAppMessage>,
    onOpen: (InAppMessage) -> Unit,
    onDismiss: (InAppMessage) -> Unit,
    modifier: Modifier = Modifier
) {
    if (messages.isEmpty()) return
    val colors = LocalCiravaExtendedColors.current
    Column(modifier = modifier.fillMaxWidth()) {
        InAppMessage.shown(messages, MAX_VISIBLE).forEach { m ->
            val fill = if (m.urgent) colors.danger else colors.info
            val ink = if (m.urgent) colors.onDanger else colors.onInfo
            val title = m.title.resolve()
            val text = m.text.resolve()
            val bannerDescription = stringResource(R.string.in_app_notification_banner_description, title, text)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(fill)
                    .padding(horizontal = CiravaSpacing.md, vertical = CiravaSpacing.sm)
                    .semantics {
                        contentDescription = bannerDescription
                        // Somebody needing help interrupts what TalkBack is saying; a routine line does not.
                        if (m.urgent) liveRegion = LiveRegionMode.Assertive
                    },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.bodyMedium, color = ink)
                    Text(text, style = MaterialTheme.typography.bodySmall, color = ink)
                }
                TextButton(onClick = { onOpen(m); onDismiss(m) }) { Text(stringResource(R.string.in_app_notification_banner_open), color = ink) }
                TextButton(onClick = { onDismiss(m) }) { Text(stringResource(R.string.in_app_notification_banner_dismiss), color = ink) }
            }
        }
    }
}

private const val MAX_VISIBLE = 3
