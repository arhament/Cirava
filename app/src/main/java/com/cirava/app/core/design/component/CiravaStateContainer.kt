package com.cirava.app.core.design.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.cirava.app.core.design.CiravaSpacing

/**
 * Layout for a surface-filling state message (empty, error, offline, and so on).
 *
 * Deliberately thin. It owns no state type, inspects nothing, and decides nothing —
 * the caller has already decided what to show. Its only job is to keep every state
 * surface in the app consistently positioned and measured.
 *
 * Cirava does not funnel every screen through one universal state model: each domain
 * models the states that actually apply to it (see UX_SYSTEM.md). This composable is a
 * shared primitive those domains can reuse, not a framework they must adopt.
 */
@Composable
fun CiravaStateContainer(
    modifier: Modifier = Modifier,
    verticalArrangement: Arrangement.Vertical = Arrangement.Center,
    horizontalAlignment: Alignment.Horizontal = Alignment.CenterHorizontally,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.xl),
        verticalArrangement = verticalArrangement,
        horizontalAlignment = horizontalAlignment
    ) {
        Column(
            modifier = Modifier.widthIn(max = MAX_MESSAGE_WIDTH),
            verticalArrangement = Arrangement.spacedBy(CiravaSpacing.sm),
            horizontalAlignment = horizontalAlignment,
            content = content
        )
    }
}

/** Keeps message text at a readable measure on tablets and large foldables. */
private val MAX_MESSAGE_WIDTH = 360.dp
