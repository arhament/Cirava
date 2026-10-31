package com.cirava.app.features.planner

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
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
    content: @Composable (Modifier) -> Unit
) {
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        ScreenHeader(title = title, onBack = onBack)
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
