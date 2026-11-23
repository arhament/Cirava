package com.cirava.app.features.planner

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import com.cirava.app.core.text.resolve
import androidx.compose.material.icons.filled.Add
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.cirava.app.core.design.component.ScreenHeader
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.core.design.CiravaSpacing

/**
 * The frame every planner screen sits in (2026-10-31): a title with a way back, and which circle the
 * screen is about.
 *
 * Found on the phone: the planner screens started at the status bar with no title and no back
 * arrow, and always showed the first circle — somebody in a family circle and a trip circle could
 * never plan for the second. Now the circle is named, and chosen here when there is more than one.
 */
@Composable
fun PlannerFrame(
    title: String,
    ui: PlannerUi,
    onBack: () -> Unit,
    onSelectCircle: (CircleId) -> Unit,
    /** Puts away the line saying what went wrong. Without it the line stays until the next change. */
    onDismissMessage: () -> Unit = {},
    /** Reads the planner again after [PlannerUi.loadProblem]. Null offers no retry. */
    onRetry: (() -> Unit)? = null,
    content: @Composable (Modifier) -> Unit
) {
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        ScreenHeader(title = title, onBack = onBack)
        // The states every planner screen shares, said here once (2026-11-23). Until now only Today
        // showed a refusal, a failure or a load in progress: a task, a list item or an announcement
        // that the server refused simply did not appear on its own screen, with no reason given.
        if (!ui.available) {
            com.cirava.app.core.design.component.EmptyState(
                title = androidx.compose.ui.res.stringResource(com.cirava.app.R.string.today_planner_isn_t_available),
                description = PlannerCopy.NO_BACKEND.resolve(),
                modifier = Modifier.testTag("planner.unavailable")
            )
            return@Column
        }
        if (ui.circles.isEmpty()) {
            com.cirava.app.core.design.component.EmptyState(
                title = PlannerCopy.NO_CIRCLE_TITLE.resolve(),
                description = PlannerCopy.NO_CIRCLE_BODY.resolve(),
                modifier = Modifier.testTag("planner.nocircle")
            )
            return@Column
        }
        if (ui.loading) {
            androidx.compose.material3.LinearProgressIndicator(modifier = Modifier.fillMaxWidth().testTag("planner.loading"))
        }
        ui.loadProblem?.let { problem ->
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = CiravaSpacing.md).testTag("planner.loadProblem"),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
            ) {
                Text(problem.resolve(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f))
                if (onRetry != null && !ui.loading) {
                    androidx.compose.material3.TextButton(onClick = onRetry, modifier = Modifier.testTag("planner.retry")) {
                        Text(androidx.compose.ui.res.stringResource(com.cirava.app.R.string.planner_try_again))
                    }
                }
            }
        }
        ui.message?.let { message ->
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = CiravaSpacing.md).testTag("planner.message"),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
            ) {
                Text(
                    message.resolve(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.weight(1f)
                )
                androidx.compose.material3.TextButton(onClick = onDismissMessage, modifier = Modifier.testTag("planner.message.dismiss")) {
                    Text(androidx.compose.ui.res.stringResource(com.cirava.app.R.string.planner_dismiss))
                }
            }
        }
        if (ui.circles.size > 1) {
            Row(
                Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = CiravaSpacing.md).testTag("planner.circles"),
                horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)
            ) {
                ui.circles.forEach { c ->
                    FilterChip(selected = c.circleId == ui.selected, onClick = { onSelectCircle(c.circleId) }, label = { Text(c.name) })
                }
            }
        } else {
            ui.circles.firstOrNull()?.let {
                Text(
                    it.name,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = CiravaSpacing.lg)
                )
            }
        }
        content(Modifier.weight(1f))
    }
}

/**
 * The add button at the end of a planner text field (2026-11-23). Tasks, lists and items could only be
 * added with the keyboard's Done key — found on the phone, where nothing on screen said how to add one,
 * and a TalkBack user had no control to find at all.
 */
@Composable
internal fun PlannerAddButton(enabled: Boolean, description: String, tag: String, onClick: () -> Unit) {
    androidx.compose.material3.IconButton(onClick = onClick, enabled = enabled, modifier = Modifier.testTag(tag)) {
        androidx.compose.material3.Icon(androidx.compose.material.icons.Icons.Filled.Add, contentDescription = description)
    }
}
