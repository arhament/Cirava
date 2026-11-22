package com.cirava.app.features.circles

import com.cirava.app.core.text.resolve
import com.cirava.app.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.ShoppingCart
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Icon
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.cirava.app.core.design.CiravaIcons
import com.cirava.app.core.design.component.ListCard
import com.cirava.app.core.design.component.ListRow
import com.cirava.app.core.design.component.ScreenHeader
import com.cirava.app.core.design.component.SectionHeader
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import com.cirava.app.core.design.CiravaElevation
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.core.design.component.CiravaStateContainer
import com.cirava.app.core.design.component.EmptyState
import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.CircleKind
import com.cirava.app.domain.circle.CircleLifecycle
import com.cirava.app.domain.circle.Membership
import com.cirava.app.domain.circle.MembershipState
import com.cirava.app.domain.circle.Role
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.ui.theme.CiravaTheme
import java.time.Instant

/** The planner's front doors (docs/adr/0044), each a section of the shared family planner. */
data class PlanShortcuts(
    val today: () -> Unit,
    val calendar: () -> Unit,
    val tasks: () -> Unit,
    val shopping: () -> Unit,
    val birthdays: () -> Unit,
    val announcements: () -> Unit
)

/**
 * What circles am I in, what am I in them, and which ones end — and what we are planning
 * together. Not a dashboard: a list where the kind, the role, and the ending are readable
 * at a glance and never encoded by colour alone.
 */
@Composable
fun CirclesOverviewScreen(
    state: CirclesOverviewState,
    now: Instant,
    onCreate: () -> Unit,
    onOpen: (CircleId) -> Unit,
    modifier: Modifier = Modifier,
    onOpenSafety: (() -> Unit)? = null,
    /** One line about a running check-in or an open alert; null keeps the screen a plain list. */
    safetyStatus: String? = null,
    onOpenDriving: (() -> Unit)? = null,
    /** One line while driving mode is on; null otherwise. */
    drivingStatus: String? = null,
    /** Whether what is shown is what the server currently says; null hides the line (docs/adr/0034). */
    syncStatus: SyncStatusLine? = null,
    onJoin: (() -> Unit)? = null,
    /** The family planner. Null on a build without it: no planning section. */
    plan: PlanShortcuts? = null
) {
    Scaffold(modifier = modifier.fillMaxSize()) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(innerPadding),
            contentPadding = PaddingValues(start = CiravaSpacing.md, end = CiravaSpacing.md, bottom = CiravaSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)
        ) {
            item {
                ScreenHeader(title = stringResource(R.string.circles_overview_circles), inset = CiravaSpacing.sm) {
                    if (onJoin != null) TextButton(onClick = onJoin, modifier = Modifier.testTag("circles.join")) { Text(stringResource(R.string.circles_overview_join)) }
                }
            }
            if (safetyStatus != null && onOpenSafety != null) {
                item { StatusCard(safetyStatus, attention = true, onClick = onOpenSafety) }
            }
            if (drivingStatus != null && onOpenDriving != null) {
                item { StatusCard(drivingStatus, attention = false, onClick = onOpenDriving) }
            }
            syncStatus?.let { line ->
                item {
                    Text(
                        line.text.resolve(),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (line.degraded) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(if (line.onRetry != null) Modifier.heightIn(min = 48.dp).clickable(onClick = line.onRetry) else Modifier)
                            .padding(horizontal = CiravaSpacing.sm, vertical = CiravaSpacing.sm)
                            .testTag("circles.sync")
                    )
                }
            }

            when (state) {
                CirclesOverviewState.NoSession -> item {
                    CiravaStateContainer { Text(stringResource(R.string.circles_overview_sign_in_to_see_your_circles), style = MaterialTheme.typography.titleMedium) }
                }
                CirclesOverviewState.Loading -> Unit
                is CirclesOverviewState.Content -> if (state.circles.isEmpty()) {
                    item {
                        EmptyState(
                            title = stringResource(R.string.circles_overview_no_circles_yet),
                            description = stringResource(R.string.circles_overview_empty_description),
                            actionLabel = stringResource(R.string.circles_overview_create_a_circle),
                            onAction = onCreate
                        )
                    }
                } else {
                    items(state.circles, key = { it.circle.id.value }) { summary ->
                        CircleRow(summary, now, onClick = { onOpen(summary.circle.id) })
                    }
                    item {
                        Button(onClick = onCreate, modifier = Modifier.padding(top = CiravaSpacing.sm)) { Text(stringResource(R.string.circles_overview_create_a_circle)) }
                    }
                }
            }

            plan?.let { p ->
                item { SectionHeader(stringResource(R.string.circles_overview_plan_together), modifier = Modifier.padding(horizontal = CiravaSpacing.sm)) }
                item {
                    ListCard {
                        ListRow(stringResource(R.string.circles_overview_today), icon = Icons.Filled.Star, subtitle = stringResource(R.string.circles_overview_what_is_on_for_your_circles_today), onClick = p.today)
                        ListRow(stringResource(R.string.circles_overview_calendar), icon = Icons.Filled.DateRange, subtitle = stringResource(R.string.circles_overview_gatherings_by_month), onClick = p.calendar)
                        ListRow(stringResource(R.string.circles_overview_tasks), icon = Icons.AutoMirrored.Filled.List, onClick = p.tasks)
                        ListRow(stringResource(R.string.circles_overview_shopping_lists), icon = Icons.Filled.ShoppingCart, onClick = p.shopping)
                        ListRow(stringResource(R.string.circles_overview_birthdays), icon = Icons.Filled.Favorite, onClick = p.birthdays)
                        ListRow(stringResource(R.string.circles_overview_announcements), icon = Icons.Filled.Notifications, onClick = p.announcements)
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusCard(text: String, attention: Boolean, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        color = if (attention) MaterialTheme.colorScheme.tertiaryContainer else MaterialTheme.colorScheme.secondaryContainer,
        contentColor = if (attention) MaterialTheme.colorScheme.onTertiaryContainer else MaterialTheme.colorScheme.onSecondaryContainer,
        shape = MaterialTheme.shapes.large,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(modifier = Modifier.padding(CiravaSpacing.md), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.md)) {
            Icon(if (attention) CiravaIcons.Shield else CiravaIcons.Car, contentDescription = null)
            Text(text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
        }
    }
}

@Composable
private fun CircleRow(summary: CircleSummary, now: Instant, onClick: () -> Unit) {
    val kindLabel = CircleCopy.kind(summary.circle.kind, now).resolve()
    val statusLabel = when (summary.lifecycle) {
        CircleLifecycle.Active -> CircleCopy.membershipState(summary.myMembership.state)
        else -> CircleCopy.lifecycle(summary.lifecycle)
    }.resolve()
    val roleLabel = CircleCopy.role(summary.myRole).resolve()
    val description = stringResource(R.string.circles_overview_row_description, summary.circle.displayName, kindLabel, roleLabel, statusLabel)

    Surface(
        onClick = onClick,
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        tonalElevation = CiravaElevation.raised,
        shape = MaterialTheme.shapes.large,
        modifier = Modifier.fillMaxWidth().semantics { contentDescription = description }
    ) {
        Row(
            modifier = Modifier.padding(CiravaSpacing.md),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.md)
        ) {
            Box(
                modifier = Modifier.size(48.dp).clip(MaterialTheme.shapes.medium).background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center
            ) { Icon(CiravaIcons.Group, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimaryContainer) }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(summary.circle.displayName, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                Text(
                    stringResource(R.string.circles_overview_row_line, kindLabel, roleLabel, statusLabel),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Preview(name = "Overview · light", showBackground = true)
@Composable
private fun OverviewPreview() {
    val now = Instant.parse("2026-09-15T12:00:00Z")
    val me = AccountId("acct_me")
    fun m(c: CircleId, role: Role) = Membership(c, me, role, MembershipState.Active, now, now)
    val family = Circle(CircleId("c1"), stringResource(R.string.circles_overview_family), CircleKind.Permanent, me, now)
    val trip = Circle(CircleId("c2"), stringResource(R.string.circles_overview_hunza_trip), CircleKind.Temporary(now.plusSeconds(3600 * 30)), me, now)
    CiravaTheme {
        CirclesOverviewScreen(
            state = CirclesOverviewState.Content(
                listOf(
                    CircleSummary(family, CircleLifecycle.Active, Role.Owner, m(family.id, Role.Owner)),
                    CircleSummary(trip, CircleLifecycle.Active, Role.Member, m(trip.id, Role.Member))
                )
            ),
            now = now, onCreate = {}, onOpen = {}
        )
    }
}

@Preview(name = "Overview · empty · dark", showBackground = true)
@Composable
private fun OverviewEmptyPreview() {
    CiravaTheme(darkTheme = true) {
        CirclesOverviewScreen(
            state = CirclesOverviewState.Content(emptyList()),
            now = Instant.EPOCH, onCreate = {}, onOpen = {}
        )
    }
}
