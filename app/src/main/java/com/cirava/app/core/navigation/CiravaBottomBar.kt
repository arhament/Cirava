package com.cirava.app.core.navigation

import androidx.annotation.StringRes
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import com.cirava.app.R
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.cirava.app.core.design.CiravaIcons

/** The five places the app is organised around. Everything else is reached from one of them. */
enum class CiravaTab(val route: String, @StringRes val label: Int, val icon: ImageVector) {
    Map(CiravaDestinations.Main.MAP, R.string.tab_map, CiravaIcons.Map),
    Circles(CiravaDestinations.Main.CIRCLES, R.string.tab_circles, CiravaIcons.Group),
    Safety(CiravaDestinations.Main.SAFETY, R.string.tab_safety, CiravaIcons.Shield),
    Messages(CiravaDestinations.Main.CONVERSATIONS, R.string.tab_messages, CiravaIcons.Chat),
    You(CiravaDestinations.Main.YOU, R.string.tab_you, Icons.Filled.Person);

    companion object {
        fun of(route: String?): CiravaTab? = entries.firstOrNull { it.route == route }
    }
}

/**
 * The bottom bar. Shown on the five top-level screens only, so a detail screen, a call or a
 * form has the whole height. [unread] and [safetyAttention] become words for TalkBack, not
 * just a dot: "Messages, 3 unread".
 */
@Composable
fun CiravaBottomBar(
    current: CiravaTab?,
    onSelect: (CiravaTab) -> Unit,
    modifier: Modifier = Modifier,
    unread: Int = 0,
    safetyAttention: Boolean = false
) {
    NavigationBar(modifier = modifier, containerColor = MaterialTheme.colorScheme.surfaceContainerLowest) {
        CiravaTab.entries.forEach { tab ->
            val label = stringResource(tab.label)
            val spoken = when {
                tab == CiravaTab.Messages && unread > 0 -> pluralStringResource(R.plurals.tab_messages_unread, unread, label, unread)
                tab == CiravaTab.Safety && safetyAttention -> stringResource(R.string.tab_needs_attention, label)
                else -> null
            }
            NavigationBarItem(
                selected = tab == current,
                onClick = { onSelect(tab) },
                icon = {
                    BadgedBox(badge = {
                        when {
                            tab == CiravaTab.Messages && unread > 0 -> Badge { Text(if (unread > 99) "99+" else unread.toString()) }
                            tab == CiravaTab.Safety && safetyAttention -> Badge(containerColor = MaterialTheme.colorScheme.tertiary)
                        }
                    }) { Icon(tab.icon, contentDescription = null) }
                },
                label = { Text(label) },
                colors = NavigationBarItemDefaults.colors(indicatorColor = MaterialTheme.colorScheme.primaryContainer),
                modifier = Modifier
                    .testTag("tab.${tab.name.lowercase()}")
                    .then(if (spoken != null) Modifier.semantics { contentDescription = spoken } else Modifier)
            )
        }
    }
}
