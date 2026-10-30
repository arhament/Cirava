package com.cirava.app.features.you

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ExitToApp
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import com.cirava.app.core.design.CiravaIcons
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.core.design.component.ListCard
import com.cirava.app.core.design.component.ListRow
import com.cirava.app.core.design.component.PersonAvatar
import com.cirava.app.core.design.component.ScreenHeader
import com.cirava.app.core.design.component.SectionHeader
import com.cirava.app.ui.theme.CiravaTheme

/** Where the "You" hub's rows lead. A null entry is a feature this build does not have: no row. */
data class YouDestinations(
    val location: () -> Unit,
    val safetySettings: () -> Unit,
    val notifications: () -> Unit,
    val account: () -> Unit,
    val driving: () -> Unit,
    val emergencyContacts: (() -> Unit)? = null,
    val automations: (() -> Unit)? = null,
    val privacy: (() -> Unit)? = null,
    val membership: (() -> Unit)? = null
)

/**
 * Everything about *you*, as one calm settings list: what you share, how you are kept safe,
 * what Cirava keeps, and your account. Every row says where it goes in words; nothing is a
 * bare icon. Membership sits here, below nothing safety-related — paying never changes
 * whether a check-in or a call for help reaches anyone.
 */
@Composable
fun YouScreen(
    accountLine: String?,
    accountKey: String,
    versionName: String,
    go: YouDestinations,
    onSignOut: () -> Unit,
    modifier: Modifier = Modifier,
    /** One short word for the membership row ("Free", "Plus"); null shows none. */
    membershipBadge: String? = null,
    drivingBadge: String? = null
) {
    Scaffold(modifier = modifier.fillMaxSize()) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(innerPadding),
            contentPadding = PaddingValues(start = CiravaSpacing.md, end = CiravaSpacing.md, bottom = CiravaSpacing.xl),
            verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)
        ) {
            item { ScreenHeader(title = "You", inset = CiravaSpacing.sm) }
            item {
                Surface(
                    onClick = go.account,
                    color = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    shape = MaterialTheme.shapes.large,
                    modifier = Modifier.fillMaxWidth().testTag("you.account")
                ) {
                    Row(
                        modifier = Modifier.padding(CiravaSpacing.md),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.md)
                    ) {
                        PersonAvatar(name = accountLine ?: "You", key = accountKey)
                        Column(modifier = Modifier.weight(1f)) {
                            Text(accountLine ?: "Your account", style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.MiddleEllipsis)
                            Text("Account & security · sign-in, devices, passkeys", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }

            go.membership?.let { open ->
                item {
                    ListCard(modifier = Modifier.padding(top = CiravaSpacing.sm)) {
                        ListRow(
                            "Membership",
                            icon = Icons.Filled.Star,
                            subtitle = "Safety features are always free",
                            badge = membershipBadge,
                            tint = MaterialTheme.colorScheme.tertiary,
                            tileColor = MaterialTheme.colorScheme.tertiaryContainer,
                            onClick = open
                        )
                    }
                }
            }

            item { SectionHeader("Sharing & safety", modifier = Modifier.padding(horizontal = CiravaSpacing.sm)) }
            item {
                ListCard {
                    ListRow("Your location", icon = Icons.Filled.LocationOn, subtitle = "What this phone shares, and with whom", onClick = go.location)
                    ListRow("Safety settings", icon = CiravaIcons.Shield, subtitle = "Check-ins and asking for help", onClick = go.safetySettings)
                    go.emergencyContacts?.let { ListRow("Emergency contacts", icon = Icons.Filled.Call, subtitle = "People told when you ask for help", onClick = it) }
                    ListRow("Driving", icon = CiravaIcons.Car, badge = drivingBadge, onClick = go.driving)
                    go.automations?.let { ListRow("Automations", icon = CiravaIcons.Bolt, subtitle = "Rules you write about yourself", onClick = it, modifier = Modifier.testTag("you.automations")) }
                }
            }

            item { SectionHeader("App", modifier = Modifier.padding(horizontal = CiravaSpacing.sm)) }
            item {
                ListCard {
                    ListRow("Notifications", icon = Icons.Filled.Notifications, onClick = go.notifications)
                    go.privacy?.let { ListRow("Privacy & data", icon = Icons.Filled.Lock, subtitle = "What Cirava keeps, download it, delete it", onClick = it) }
                    ListRow("Account & security", icon = Icons.Filled.Settings, onClick = go.account)
                    ListRow("About Cirava", icon = Icons.Filled.Info, subtitle = "Version $versionName", showChevron = false)
                }
            }

            item {
                ListCard(modifier = Modifier.padding(top = CiravaSpacing.md)) {
                    ListRow(
                        "Sign out",
                        icon = Icons.AutoMirrored.Filled.ExitToApp,
                        tint = MaterialTheme.colorScheme.error,
                        tileColor = MaterialTheme.colorScheme.errorContainer,
                        showChevron = false,
                        onClick = onSignOut
                    )
                }
            }
        }
    }
}

@Preview(name = "You · light", showBackground = true, heightDp = 900)
@Composable
private fun YouPreview() {
    CiravaTheme {
        YouScreen(
            accountLine = "sana@example.com",
            accountKey = "acct_1",
            versionName = "1.0",
            go = YouDestinations({}, {}, {}, {}, {}, {}, {}, {}, {}),
            onSignOut = {},
            membershipBadge = "Free"
        )
    }
}
